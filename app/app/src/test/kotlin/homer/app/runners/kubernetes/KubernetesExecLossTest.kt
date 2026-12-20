package homer.app.runners.kubernetes

import homer.app.exceptions.PodFailedDuringExecutionException
import homer.app.executors.execLossSink
import homer.app.infra.ExecLossSink
import homer.app.infra.ExecOutput
import homer.app.infra.ExecRequest
import homer.app.infra.SecretRedactor
import homer.app.models.ExecLoss
import homer.app.models.PodTermination
import io.kubernetes.client.openapi.apis.CoreV1Api
import io.kubernetes.client.openapi.models.CoreV1EventList
import io.mockk.every
import io.mockk.mockk
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import io.opentelemetry.sdk.trace.export.SpanExporter
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What a lost exec channel records, ending by ending, and that the step's own behaviour is untouched (ADR-0103). */
class KubernetesExecLossTest {
    @Test
    fun `every ending is recorded, and none of them changes the step's decision`(
        @TempDir tmp: Path,
    ) = runTest {
        for (ending in endings()) {
            val pod = LostPod(ending)
            val seen = mutableListOf<PodTermination>()
            val recorded = mutableListOf<ExecLoss>()

            val thrown =
                assertThrows<PodFailedDuringExecutionException> {
                    pod.executor(runningPodApi(), seen).cmd(request(), output(tmp, recorded))
                }

            assertEquals(ending.kind, seen.single().execLoss?.kind, "the ending's kind: ${ending.kind}")
            assertEquals(listOf(ending.kind), recorded.map { it.kind }, "one sink call per loss: ${ending.kind}")
            assertEquals(ending.closeCode, seen.single().execLoss?.closeCode, "the close code: ${ending.kind}")
            assertEquals(ending.status, seen.single().execLoss?.status != null, "whether the pod's status was kept: ${ending.kind}")
            assertEquals(EXEC_CHANNEL_LOST, thrown.reason, "the loss is still a loss: ${ending.kind}")
            assertEquals(EXEC_CHANNEL_LOST, seen.single().reason, "the termination still names the loss: ${ending.kind}")
            assertEquals(seen.single().message, thrown.message, "the step error is the termination's own sentence: ${ending.kind}")
            assertTrue(
                thrown.message.orEmpty().contains("exec channel to pod pod-1 was lost while the pod was running"),
                "the message still names the case (${ending.kind}): ${thrown.message}",
            )
            assertTrue(
                thrown.message.orEmpty().contains("ended without an exit status"),
                "the message still says the channel ended without a status (${ending.kind}): ${thrown.message}",
            )
            assertNull(seen.single().launched, "without the opt-in the loss states no launch: ${ending.kind}")
            assertTrue(KILL_ARGV in pod.started, "the leftover command is still killed pod-wide (${ending.kind}): ${pod.started}")
        }
    }

    @Test
    fun `a re-exec of an unstarted command records the loss it re-ran from and runs the command once more`(
        @TempDir tmp: Path,
    ) = runTest {
        val recorded = mutableListOf<ExecLoss>()
        val attempts = mutableListOf<List<String>>()
        val probe = ExecEndingProbe()
        probe.closed(1006, "gone")
        val lost = ObservedExecProcess(fakeProcess(exit = EXEC_NO_EXIT_STATUS_SENTINEL), probe)
        val client =
            KubernetesExecClient { _, _, argv, _ ->
                val other = argv == KILL_ARGV || isEnvUpload(argv) || argv.take(3) == listOf("rm", "-f", "--")
                when {
                    other -> {
                        fakeProcess()
                    }

                    argv.getOrNull(2) == PodProcessControl.CLAIM_CHECK -> {
                        fakeProcess(PodProcessControl.CLAIM_UNTAKEN)
                    }

                    else -> {
                        attempts += argv
                        if (attempts.size == 1) lost else fakeProcess()
                    }
                }
            }
        val executor =
            KubernetesShellExecutor(
                client,
                runningPodApi(),
                "homer",
                "pod-1",
                KubernetesExecSettings(maxRunSeconds = 86_400L, retryUnstartedExec = true),
                { },
            )

        val result =
            executor.cmd(request(), ExecOutput(stdOut = tmp.resolve("out"), stdErr = tmp.resolve("err"), execLoss = sink(recorded)))

        assertEquals(0, result.exitCode)
        assertEquals(2, attempts.size, "the command is re-exec'd exactly once: $attempts")
        assertEquals(listOf("no_status_close"), recorded.map { it.kind }, "the re-run's loss is recorded: $recorded")
    }

    @Test
    fun `a step whose re-exec budget is spent fails with the loss of the attempt that exhausted it`(
        @TempDir tmp: Path,
    ) = runTest {
        val recorded = mutableListOf<ExecLoss>()
        val seen = mutableListOf<PodTermination>()
        val attempts = mutableListOf<List<String>>()
        val probe = ExecEndingProbe()
        probe.closed(1006, "gone")
        val lost = ObservedExecProcess(fakeProcess(exit = EXEC_NO_EXIT_STATUS_SENTINEL), probe)
        val client =
            KubernetesExecClient { _, _, argv, _ ->
                val other = argv == KILL_ARGV || isEnvUpload(argv) || argv.take(3) == listOf("rm", "-f", "--")
                when {
                    other -> {
                        fakeProcess()
                    }

                    argv.getOrNull(2) == PodProcessControl.CLAIM_CHECK -> {
                        fakeProcess(PodProcessControl.CLAIM_UNTAKEN)
                    }

                    else -> {
                        attempts += argv
                        lost
                    }
                }
            }
        val executor =
            KubernetesShellExecutor(
                client,
                runningPodApi(),
                "homer",
                "pod-1",
                KubernetesExecSettings(maxRunSeconds = 86_400L, retryUnstartedExec = true),
                { seen += it },
            )

        val thrown =
            assertThrows<PodFailedDuringExecutionException> {
                executor.cmd(request(), output(tmp, recorded))
            }

        assertEquals(EXEC_CHANNEL_LOST, thrown.reason, "the spent budget is still a loss: ${thrown.message}")
        assertEquals(2, attempts.size, "the step re-exec'd until the budget was spent: $attempts")
        assertEquals(listOf("no_status_close", "no_status_close"), recorded.map { it.kind }, "each lost attempt is recorded")
        assertEquals("no_status_close", seen.single().execLoss?.kind, "the failure carries the last attempt's loss")
        assertTrue(
            thrown.message.orEmpty().contains("exec channel to pod pod-1 was lost before the command launched"),
            "the message still names the case: ${thrown.message}",
        )
    }

    @Test
    fun `a re-exec with no time left for one exit poll fails with its loss instead of re-running`(
        @TempDir tmp: Path,
    ) = runTest {
        val recorded = mutableListOf<ExecLoss>()
        val seen = mutableListOf<PodTermination>()
        val attempts = mutableListOf<List<String>>()
        val probe = ExecEndingProbe()
        probe.closed(1006, "gone")
        val lost = ObservedExecProcess(fakeProcess(exit = EXEC_NO_EXIT_STATUS_SENTINEL), probe)
        val client =
            KubernetesExecClient { _, _, argv, _ ->
                val other = argv == KILL_ARGV || isEnvUpload(argv) || argv.take(3) == listOf("rm", "-f", "--")
                when {
                    other -> {
                        fakeProcess()
                    }

                    argv.getOrNull(2) == PodProcessControl.CLAIM_CHECK -> {
                        fakeProcess(PodProcessControl.CLAIM_UNTAKEN)
                    }

                    else -> {
                        attempts += argv
                        lost
                    }
                }
            }
        val executor =
            KubernetesShellExecutor(
                client,
                runningPodApi(),
                "homer",
                "pod-1",
                KubernetesExecSettings(maxRunSeconds = 86_400L, retryUnstartedExec = true),
                { seen += it },
            )
        // The step's timeout is spent before the first loss is noticed, so a re-exec could only
        // die as a timeout past the claim check that disproved the pod-wide kill.
        val request = ExecRequest(command = listOf("true"), timeout = 10.milliseconds, env = mapOf("TOKEN" to SECRET))

        val thrown =
            assertThrows<PodFailedDuringExecutionException> {
                executor.cmd(request, output(tmp, recorded))
            }

        assertEquals(EXEC_CHANNEL_LOST, thrown.reason, "the lost channel is still the failure: ${thrown.message}")
        assertEquals(1, attempts.size, "no re-exec without the time for one exit poll: $attempts")
        assertEquals(listOf("no_status_close"), recorded.map { it.kind }, "the attempt's loss is recorded")
        assertEquals("no_status_close", seen.single().execLoss?.kind)
        assertTrue(
            thrown.message.orEmpty().contains("exec channel to pod pod-1 was lost before the command launched"),
            "the message still names the case: ${thrown.message}",
        )
    }

    @Test
    fun `a recorded loss carries no env value and no exec URL`(
        @TempDir tmp: Path,
    ) = runTest {
        for (ending in endings()) {
            val pod = LostPod(ending)
            val recorded = mutableListOf<ExecLoss>()

            assertThrows<PodFailedDuringExecutionException> {
                pod.executor(runningPodApi(), mutableListOf()).cmd(request(), output(tmp, recorded))
            }

            val text = recorded.single().toString()
            assertFalse(text.contains(SECRET), "the env value must not be recorded (${ending.kind}): $text")
            assertFalse(text.contains(ENCODED), "the encoded env value must not be recorded (${ending.kind}): $text")
            assertFalse(text.contains("command="), "the exec URL must not be recorded (${ending.kind}): $text")
        }
    }

    @Test
    fun `a status frame's fields reach the record, redacted`(
        @TempDir tmp: Path,
    ) = runTest {
        val recorded = mutableListOf<ExecLoss>()
        val pod = LostPod(endings().first { it.kind == "failure_status_no_exit" })

        assertThrows<PodFailedDuringExecutionException> {
            pod.executor(runningPodApi(), mutableListOf()).cmd(request(), output(tmp, recorded))
        }

        val status = assertNotNull(recorded.single().status)
        assertEquals("Failure", status.status)
        assertEquals("InternalError", status.reason)
        assertTrue(status.message.contains("***"), "the pod's message is masked: ${status.message}")
        assertEquals(listOf("Cause: see ***"), status.causes)
        assertTrue(recorded.single().closeReason.contains("[exec URL]"), "the close reason is masked: ${recorded.single().closeReason}")
    }

    @Test
    fun `a secret shorter than the credential floor never reaches span attributes, runner termination or the step error (CWE-532)`(
        @TempDir tmp: Path,
    ) = runTest {
        val secret = "q7z"
        val redactor = SecretRedactor.from(mapOf("SHORT" to secret), setOf("SHORT"))
        val status =
            """{"status":"Failure","reason":"R-$secret","message":"see $secret",""" +
                """"details":{"causes":[{"reason":"C","message":"also $secret"}]}}"""
        val ending =
            Ending("failure_status_no_exit", 1006, true) {
                val bytes = status.toByteArray()
                it.statusChunk(bytes, 0, bytes.size)
                it.closed(1006, "closed after $secret at wss://api/exec?command=true")
            }
        val pod = LostPod(ending, cause = RuntimeException("cause quoting $secret"))
        val seen = mutableListOf<PodTermination>()
        val recorded = mutableListOf<ExecLoss>()
        val exporter = CollectingExporter()
        val span =
            SdkTracerProvider
                .builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter))
                .build()
                .get("test")
                .spanBuilder("command_execution_1")
                .startSpan()
        val output =
            ExecOutput(
                stdOut = tmp.resolve("out"),
                stdErr = tmp.resolve("err"),
                execLoss =
                    ExecLossSink { loss ->
                        recorded += loss
                        span.execLossSink().record(loss)
                    },
                redactor = redactor,
            )

        val thrown =
            assertThrows<PodFailedDuringExecutionException> {
                pod.executor(runningPodApi(), seen).cmd(request(env = mapOf("SHORT" to secret)), output)
            }
        span.end()

        val loss = assertNotNull(seen.single().execLoss)
        assertFalse(loss.toString().contains(secret), "the loss record masks the short secret: $loss")
        assertFalse(seen.single().message.contains(secret), "runner.termination.message masks it: ${seen.single().message}")
        assertFalse(thrown.message.orEmpty().contains(secret), "the step error masks it: ${thrown.message}")
        assertTrue(seen.single().message.contains("***"), "the value is masked, not dropped: ${seen.single().message}")
        assertTrue(thrown.message.orEmpty().contains("***"), "the step error masks the value: ${thrown.message}")
        assertEquals(listOf(loss), recorded, "the loss reaches the sink once")
        val spanData = exporter.spans.single()
        val attributes = "${spanData.attributes.asMap()} ${spanData.events.single().attributes.asMap()}"
        assertFalse(attributes.contains(secret), "the span attributes and event mask the short secret: $attributes")
        assertTrue(attributes.contains("***"), "the span masks the value: $attributes")
    }

    @Test
    fun `a secret resolved only from the host environment never reaches the exec-loss record (CWE-532)`(
        @TempDir tmp: Path,
    ) = runTest {
        val hostSecret = "hostonly-q9w1"
        val redactor =
            SecretRedactor.from(emptyMap(), setOf("HOST_TOKEN"), hostEnv = { if (it == "HOST_TOKEN") hostSecret else null })
        val status =
            """{"status":"Failure","message":"see $hostSecret","details":{"causes":[{"reason":"C","message":"$hostSecret"}]}}"""
        val ending =
            Ending("failure_status_no_exit", 1006, true) {
                val bytes = status.toByteArray()
                it.statusChunk(bytes, 0, bytes.size)
                it.closed(1006, "closed after $hostSecret")
            }
        val recorded = mutableListOf<ExecLoss>()
        val seen = mutableListOf<PodTermination>()

        val thrown =
            assertThrows<PodFailedDuringExecutionException> {
                LostPod(ending, cause = RuntimeException("cause quoting $hostSecret"))
                    .executor(runningPodApi(), seen)
                    .cmd(request(env = emptyMap()), output(tmp, recorded, redactor))
            }

        val text = recorded.single().toString() + seen.single().message + thrown.message.orEmpty()
        assertFalse(text.contains(hostSecret), "the host-resolved secret must not be recorded: $text")
        assertTrue(text.contains("***"), "the value is masked, not dropped: $text")
    }

    @Test
    fun `an ordinary exit records no loss`(
        @TempDir tmp: Path,
    ) = runTest {
        val recorded = mutableListOf<ExecLoss>()
        val seen = mutableListOf<PodTermination>()
        val executor = executor(plainClient(exit = 2), runningPodApi(), seen)

        val result = executor.cmd(request(), output(tmp, recorded))

        assertEquals(2, result.exitCode)
        assertEquals(emptyList(), recorded)
        assertEquals(emptyList(), seen)
    }

    @Test
    fun `a process the runner did not open over the exec websocket records no loss`(
        @TempDir tmp: Path,
    ) = runTest {
        val recorded = mutableListOf<ExecLoss>()
        val seen = mutableListOf<PodTermination>()
        val client = plainClient(exit = EXEC_NO_EXIT_STATUS_SENTINEL)

        val thrown =
            assertThrows<PodFailedDuringExecutionException> {
                executor(client, runningPodApi(), seen).cmd(request(), output(tmp, recorded))
            }

        assertEquals(EXEC_CHANNEL_LOST, thrown.reason, "the loss is still a loss")
        assertEquals(emptyList(), recorded, "nothing to record without an observed channel")
        assertNull(seen.single().execLoss)
    }

    private fun sink(recorded: MutableList<ExecLoss>) = ExecLossSink { recorded += it }

    private fun output(
        tmp: Path,
        recorded: MutableList<ExecLoss>,
        redactor: SecretRedactor = SecretRedactor.NONE,
    ) = ExecOutput(stdOut = tmp.resolve("out"), stdErr = tmp.resolve("err"), execLoss = sink(recorded), redactor = redactor)

    private fun request(env: Map<String, String> = mapOf("TOKEN" to SECRET)) =
        ExecRequest(command = listOf("true"), timeout = 10.seconds, env = env)

    private fun executor(
        client: KubernetesExecClient,
        api: CoreV1Api,
        seen: MutableList<PodTermination>,
    ) = KubernetesShellExecutor(
        client,
        api,
        "homer",
        "pod-1",
        KubernetesExecSettings(maxRunSeconds = 86_400L),
        { seen += it },
    )

    /** A pod whose command's channel ends [ending]'s way, with every other exec of the step answering as usual. */
    private class LostPod(
        private val ending: Ending,
        private val cause: Throwable? = null,
    ) {
        val started = mutableListOf<List<String>>()
        private val probe = ExecEndingProbe()
        private val command =
            ObservedExecProcess(
                mockk(relaxed = true) {
                    every { inputStream } returns ByteArrayInputStream(ByteArray(0))
                    every { errorStream } returns ByteArrayInputStream(ByteArray(0))
                    every { outputStream } returns ByteArrayOutputStream()
                    every { waitFor(any<Long>(), any<TimeUnit>()) } returns true
                    if (cause != null) {
                        every { exitValue() } throws cause
                    } else {
                        every { exitValue() } returns EXEC_NO_EXIT_STATUS_SENTINEL
                    }
                },
                probe,
            )

        init {
            ending.prepare(probe)
        }

        val client =
            KubernetesExecClient { _, _, argv, _ ->
                started += argv
                if (argv == KILL_ARGV || isEnvUpload(argv) || argv.take(3) == listOf("rm", "-f", "--")) {
                    fakeProcess()
                } else {
                    command
                }
            }

        fun executor(
            api: CoreV1Api,
            seen: MutableList<PodTermination>,
        ) = KubernetesShellExecutor(
            client,
            api,
            "homer",
            "pod-1",
            KubernetesExecSettings(maxRunSeconds = 86_400L),
            { seen += it },
        )
    }

    private class Ending(
        val kind: String,
        val closeCode: Int?,
        val status: Boolean,
        val prepare: (ExecEndingProbe) -> Unit,
    )

    private class CollectingExporter : SpanExporter {
        val spans = mutableListOf<SpanData>()

        override fun export(spans: Collection<SpanData>): CompletableResultCode {
            this.spans.addAll(spans)
            return CompletableResultCode.ofSuccess()
        }

        override fun flush(): CompletableResultCode = CompletableResultCode.ofSuccess()

        override fun shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()
    }

    private companion object {
        const val SECRET = "s3cr3t/t0ken+value"
        val ENCODED = URLEncoder.encode(SECRET, StandardCharsets.UTF_8)
        val KILL_ARGV = listOf("sh", "-c", "kill -KILL -1")
        val CLOSE_REASON = "closed after TOKEN=$SECRET at wss://api/exec?command=true"
        val UNPARSABLE = "not json at all".toByteArray()
        val FAILURE =
            (
                """{"status":"Failure","reason":"InternalError","message":"lost after TOKEN=$SECRET",""" +
                    """"details":{"causes":[{"reason":"Cause","message":"see $SECRET"}]}}"""
            ).toByteArray()

        fun endings(): List<Ending> =
            listOf(
                Ending("no_status_close", 1006, false) { it.closed(1006, CLOSE_REASON) },
                Ending("unparsable_status", 1006, false) {
                    it.statusChunk(UNPARSABLE, 0, UNPARSABLE.size)
                    it.closed(1006, CLOSE_REASON)
                },
                Ending("failure_status_no_exit", 1006, true) {
                    it.statusChunk(FAILURE, 0, FAILURE.size)
                    it.closed(1006, CLOSE_REASON)
                },
                Ending("client_closed", null, false) { it.markClientClosed() },
            )

        fun fakeProcess(exit: Int = 0): Process =
            mockk(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream(ByteArray(0))
                every { errorStream } returns ByteArrayInputStream(ByteArray(0))
                every { outputStream } returns ByteArrayOutputStream()
                every { waitFor(any<Long>(), any<TimeUnit>()) } returns true
                every { exitValue() } returns exit
            }

        fun isEnvUpload(argv: List<String>) = argv.getOrNull(3) == KubernetesWorkspaceSync.PRIVATE_EXTRACT_NAME

        /** The step's own execs — the env upload, its cleanup and the pod-wide kill — answer as usual, the command's as [exit]. */
        fun plainClient(exit: Int): KubernetesExecClient =
            KubernetesExecClient { _, _, argv, _ ->
                val bookkeeping = isEnvUpload(argv) || argv.take(3) == listOf("rm", "-f", "--") || argv == KILL_ARGV
                fakeProcess(exit = if (bookkeeping) 0 else exit)
            }

        fun runningPodApi(): CoreV1Api {
            val api = podStatusApi(podWithStatus("Running"))
            every { api.listNamespacedEvent(any()) } returns
                mockk(relaxed = true) {
                    every { fieldSelector(any()) } returns this
                    every { execute() } returns CoreV1EventList()
                }
            return api
        }
    }
}
