// The app's checks on the JVM (`./gradlew :android:testAndroidHostTest`): the
// platform-independent core and the screens' pure logic. Each file's checks
// print a line per check and fail at the end if one did.

import java.nio.file.Files
import kotlin.test.Test

class AppTest {
    @Test fun core() = coreChecks()
    @Test fun assistant() = assistantChecks()
    @Test fun conversations() = conversationsChecks()
    @Test fun a2ui() = a2uiChecks()
    @Test fun outbox() = outboxChecks()
    @Test fun hotspot() = hotspotChecks()
    @Test fun portSearch() = portSearchChecks()
    @Test fun shellStart() = shellStartChecks()
    @Test fun clickNLoad() = clickNLoadChecks()
    @Test fun attachment() = attachmentChecks()
    @Test fun circleSelect() = circleSelectChecks()
    @Test fun composerControls() = composerControlsChecks()
    @Test fun callLink() = callLinkChecks()
    @Test fun cleanup() = cleanupChecks()
    @Test fun lookup() = lookupChecks()
    @Test fun waits() = waitsChecks()
    @Test fun energyColors() = energyColorsChecks()
    @Test fun geminiEnergy() = geminiEnergyChecks()
    @Test fun gsound() = gsoundChecks()
    @Test fun subscriptions() = subscriptionsChecks()
    @Test fun gmessages() = gmessagesChecks()
    @Test fun browser() = browserChecks()
    @Test fun speech() = speechChecks()
    @Test fun apkDelta() = apkDeltaChecks()
    @Test fun watchAgents() = watchAgentsChecks()
    @Test fun phoneFirst() = phoneFirstChecks()
    @Test fun tunnel() = tunnelChecks()
    @Test fun chatLabels() = chatLabelsChecks()
    @Test fun transcriptRows() = transcriptRowsChecks()
    @Test fun keyboardDrag() = keyboardDragChecks()
    @Test fun audio() = audioChecks()
    @Test fun callGuard() = callGuardChecks()
    @Test fun screenContext() = screenContextChecks()
    @Test fun smartHome() = smartHomeChecks()
    @Test fun googlePeople() = googlePeopleChecks()
    @Test fun gatewayMatrix() = gatewayMatrixChecks()
    @Test fun gatewayHome() = gatewayHomeChecks()
    @Test fun markdown() = markdownChecks()
    @Test fun adbWire() = adbWireChecks()
    @Test fun micShare() = micShareChecks()
    @Test fun remoteButtonMap() = remoteButtonMapChecks()
    @Test fun wakeModel() = wakeModelChecks()

    /** The remote-write body, decoded by the reference snappy too (remote_write_decode.py) where python3 has it. */
    @Test
    fun metrics() {
        val out = Files.createTempDirectory("metrics").resolve("remote-write.bin").toString()
        metricsChecks(out)
        val python = System.getenv("PRISM_SNAPPY_PYTHON") ?: "python3"
        val hasSnappy = runCatching {
            ProcessBuilder(python, "-I", "-c", "import snappy").redirectErrorStream(true).start().waitFor() == 0
        }.getOrDefault(false)
        if (!hasSnappy) {
            println("skipped remote_write_decode.py: $python has no snappy (python-snappy; PRISM_SNAPPY_PYTHON names another)")
            return
        }
        val decode = ProcessBuilder(python, "-I", "test/remote_write_decode.py", out).inheritIO().start()
        check(decode.waitFor() == 0) { "remote_write_decode.py failed" }
    }
}
