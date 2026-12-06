package top.yexkr.findscanner

import android.app.Application
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import top.yexkr.findscanner.data.*
import top.yexkr.findscanner.scanner.SignalCollector
import top.yexkr.findscanner.scanner.CollectionOptions
import top.yexkr.findscanner.scanner.AndroidSignalCollector
import top.yexkr.findscanner.scanner.PrivilegedWifiScanner
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class PipelineInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val app get() = context.applicationContext as Application
    private fun database(name: String) = Room.databaseBuilder(context, ScannerDatabase::class.java, name).build()
    private fun testFrame(config: ConnectionConfig, session: String, window: SamplingWindow, now: Long) = SignalFrame(
        UUID.randomUUID().toString(), session, config.region, config.deviceId, window.startedAt, window.endedAt(now),
        listOf(RadioSignal("AA:BB:CC:DD:EE:01", -50, window.startedAt, now - window.startedElapsed, true)), emptyList(), null,
        SensorStatuses(SensorStatus("ok"), SensorStatus("empty"), SensorStatus("unavailable", "no_fix"))
    )
    private class Settings : ConnectionSettings {
        override val config = MutableStateFlow(ConnectionConfig())
        override suspend fun save(config: ConnectionConfig) { this.config.value = config }
    }
    private inner class Collector : SignalCollector {
        var active = false
        var starts = 0
        var options: CollectionOptions? = null
        override fun start() { active = true; starts++ }
        override fun start(options: CollectionOptions) { this.options = options; start() }
        override fun stop() { active = false }
        override fun deviceStatus() = "test hardware"
        override fun snapshot(config: ConnectionConfig, sessionId: String, window: SamplingWindow, nowElapsed: Long) = testFrame(config, sessionId, window, nowElapsed)
    }
    private class Gateway : ScannerGateway {
        var connects = 0; var uploads = 0; var inferences = 0
        var heldResponse: CompletableDeferred<Unit>? = null
        override suspend fun connect(config: ConnectionConfig): ConnectResponse { connects++; return ConnectResponse(1, true) }
        override suspend fun upload(record: SampleRecord): SampleAck { uploads++; return SampleAck(record.id, "accepted", emptyList(), SampleQuality(1, 0, 1, 20.0, true, emptyList())) }
        override suspend fun infer(config: ConnectionConfig, frame: SignalFrame): InferenceResponse {
            inferences++
            // Emulates a callback/network implementation that completes even after cancellation.
            heldResponse?.let { withContext(NonCancellable) { it.await() } }
            return InferenceResponse(frame.id, System.currentTimeMillis(), "ok", listOf(Candidate("餐厅", 1.0)))
        }
    }
    private class PrivilegedScanner : PrivilegedWifiScanner {
        override var enabled = false
        override var onUnavailable: (() -> Unit)? = null
        var permissionResult = CompletableDeferred<Unit>()
        override fun ready() = enabled
        override suspend fun enable() { permissionResult.await(); enabled = true }
        override suspend fun startScan() = ""
        override fun disable() { enabled = false }
        override fun close() { disable() }
    }

    @Test fun shizukuGateBlocksPendingAndDeniedAuthorizationAndPausesOnDisconnect(): Unit = runBlocking {
        val name = "test-${UUID.randomUUID()}.db"; val db = database(name)
        val bridge = PrivilegedScanner(); val collector = Collector()
        val repo = ScannerRepository(RoomRecordStore(db), Gateway())
        val holder = ViewModelStore()
        val model = withContext(Dispatchers.Main) {
            ScannerViewModel(app, repo, Settings(), collector, 500, { bridge }).also { holder.put("test", it) }
        }
        try {
            withTimeout(5_000) { model.state.first { it.ready } }
            withContext(Dispatchers.Main) {
                model.useShizuku(true)
                model.continueWelcome()
                assertEquals(Page.Permissions, model.state.value.page)
                assertTrue(model.state.value.shizukuBusy)
            }
            bridge.permissionResult.completeExceptionally(IllegalStateException("未获得 Shizuku 授权"))
            withTimeout(5_000) { model.state.first { !it.shizukuBusy } }
            assertEquals(Page.Permissions, model.state.value.page)
            assertTrue(model.state.value.shizukuEnabled)
            assertFalse(model.state.value.shizukuReady)
            bridge.permissionResult = CompletableDeferred()
            withContext(Dispatchers.Main) { model.continueWelcome() }
            assertEquals(Page.Permissions, model.state.value.page)
            bridge.permissionResult.complete(Unit)
            withTimeout(5_000) { model.state.first { it.shizukuReady } }
            // Authorization alone must not advance the page; a fresh click is required.
            assertEquals(Page.Permissions, model.state.value.page)
            withContext(Dispatchers.Main) { model.continueWelcome() }
            assertEquals(Page.Connection, model.state.value.page)
            connect(model, "debug")
            withContext(Dispatchers.Main) {
                model.location("测试点"); model.prepareCollection(); model.toggleCollection()
                assertTrue(collector.active)
                bridge.enabled = false; bridge.onUnavailable?.invoke()
                assertFalse(collector.active)
                assertFalse(model.state.value.running)
                assertFalse(model.state.value.shizukuReady)
                model.toggleCollection()
                assertFalse(collector.active)
                model.navigate(Page.Permissions); model.useShizuku(false); model.continueWelcome()
                assertEquals(Page.Connection, model.state.value.page)
            }
        } finally {
            withContext(Dispatchers.Main) { holder.clear() }
            db.close(); context.deleteDatabase(name)
        }
    }
    private suspend fun connect(model: ScannerViewModel, server: String) {
        withTimeout(5_000) { model.state.first { it.ready } }
        withContext(Dispatchers.Main) {
            model.setForeground(true); model.navigate(Page.Connection)
            model.editServer(server); model.editRegion("测试区域"); model.editDevice("test-device"); model.connect()
        }
        withTimeout(5_000) { model.state.first { it.page == Page.Home } }
    }

    @Test fun collectionOptionsReachScannerAndRequireAtLeastOneRadio(): Unit = runBlocking {
        val name = "test-${UUID.randomUUID()}.db"
        val db = database(name)
        val collector = Collector()
        val modelStore = ViewModelStore()
        val model = withContext(Dispatchers.Main) {
            ScannerViewModel(app, ScannerRepository(RoomRecordStore(db), Gateway()), Settings(), collector, 500)
                .also { modelStore.put("test", it) }
        }
        try {
            connect(model, "debug")
            withContext(Dispatchers.Main) {
                model.samplingInterval(60)
                model.samplingInterval(7)
                model.collectBluetooth(false)
                model.location("测试点")
                model.prepareCollection()
                model.toggleCollection()
                assertEquals(CollectionOptions(60, true, false), collector.options)
                val starts = collector.starts
                model.collectWifi(false)
                assertEquals(CollectionOptions(60, true, false), model.state.value.collectionOptions)
                assertEquals(starts, collector.starts)
                assertTrue(model.state.value.running)
                model.collectBluetooth(true)
                model.collectWifi(false)
                assertEquals(CollectionOptions(60, false, true), collector.options)
                assertEquals(starts + 2, collector.starts)
                model.collectBluetooth(false)
                assertEquals(CollectionOptions(60, false, true), model.state.value.collectionOptions)
                model.samplingInterval(5)
                assertEquals(CollectionOptions(5, false, true), collector.options)
                model.setForeground(false)
                assertFalse(collector.active)
                assertEquals(CollectionOptions(5, false, true), model.state.value.collectionOptions)
            }
        } finally {
            withContext(Dispatchers.Main) { modelStore.clear() }
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun bluetoothOnlyCollectionOmitsWifiAndDoesNotAccessShizuku() {
        val collector = AndroidSignalCollector(context) { error("蓝牙采集不应访问 Shizuku") }
        try {
            collector.start(CollectionOptions(wifiEnabled = false))
            val now = android.os.SystemClock.elapsedRealtime()
            val frame = collector.snapshot(ConnectionConfig("debug", "测试", "device"), "test", SamplingWindow(now, 1_000), now)
            assertTrue(frame.wifi.isEmpty())
            assertEquals(SensorStatus("disabled", "collection_disabled"), frame.sensors.wifi)
        } finally { collector.stop() }
    }

    @Test fun samplingWindowsUseTheSameIntervalAsWifiScanning(): Unit = runBlocking {
        val name = "test-${UUID.randomUUID()}.db"
        val db = database(name)
        val collector = Collector()
        val repository = ScannerRepository(RoomRecordStore(db), Gateway())
        val modelStore = ViewModelStore()
        val model = withContext(Dispatchers.Main) {
            ScannerViewModel(app, repository, Settings(), collector).also { modelStore.put("test", it) }
        }
        try {
            connect(model, "debug")
            withContext(Dispatchers.Main) {
                model.samplingInterval(5)
                model.location("测试点")
                model.prepareCollection()
                model.toggleCollection()
            }
            val first = withTimeout(8_000) { repository.samples.first { it.isNotEmpty() } }.single().frame
            assertEquals(5_000L, first.windowEndedAt - first.windowStartedAt)
            assertEquals(5, collector.options?.intervalSeconds)
            withContext(Dispatchers.Main) {
                model.pause()
                model.collectWifi(false)
                model.samplingInterval(10)
                model.toggleCollection()
            }
            val second = withTimeout(13_000) { repository.samples.first { it.size >= 2 } }.first().frame
            assertEquals(10_000L, second.windowEndedAt - second.windowStartedAt)
            assertEquals(CollectionOptions(10, false, true), collector.options)
        } finally {
            withContext(Dispatchers.Main) { modelStore.clear() }
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun roomSurvivesCloseAndReopenWithoutChangingPayloadOrDestination(): Unit = runBlocking {
        val name = "test-${UUID.randomUUID()}.db"
        var db = database(name)
        try {
            val config = ConnectionConfig("debug", "测试", "id")
            val frame = testFrame(config, UUID.randomUUID().toString(), SamplingWindow(0, 1_000), 10_000)
            var repo = ScannerRepository(RoomRecordStore(db), Gateway())
            repo.save(config, frame, "  餐厅 (1,2)  ")
            repo.saveInference(InferenceHistory(frame, null, "无模型"))
            val original = repo.samples.value.single()
            db.close(); db = database(name)
            repo = ScannerRepository(RoomRecordStore(db), Gateway()); repo.reload()
            assertEquals(original, repo.samples.value.single())
            assertEquals("餐厅 (1,2)", repo.samples.value.single().locationLabel)
            assertEquals(UploadStatus.LOCAL_ONLY, repo.samples.value.single().status)
            assertEquals(frame, repo.inferences.value.single().frame)
        } finally { db.close(); context.deleteDatabase(name) }
    }

    @Test fun debugCollectionPausesOnBackgroundAndRequiresManualResume(): Unit = runBlocking {
        val name = "test-${UUID.randomUUID()}.db"; val db = database(name)
        val gateway = Gateway(); val collector = Collector(); val settings = Settings()
        val repo = ScannerRepository(RoomRecordStore(db), gateway)
        val holder = ViewModelStore()
        val model = withContext(Dispatchers.Main) { ScannerViewModel(app, repo, settings, collector, 500).also { holder.put("test", it) } }
        try {
            connect(model, " DeBuG ")
            assertEquals(0, gateway.connects); assertFalse(model.state.value.inferenceReady)
            withContext(Dispatchers.Main) { model.location(" 餐厅 "); model.prepareCollection(); model.toggleCollection() }
            delay(100); assertTrue(repo.samples.value.isEmpty())
            withTimeout(5_000) { repo.samples.first { it.isNotEmpty() } }
            withContext(Dispatchers.Main) { model.setForeground(false) }
            delay(150)
            val count = repo.samples.value.size
            delay(650); assertEquals(count, repo.samples.value.size)
            assertFalse(model.state.value.running); assertFalse(collector.active)
            assertTrue(repo.samples.value.all { it.status == UploadStatus.LOCAL_ONLY })
            withContext(Dispatchers.Main) { model.setForeground(true) }
            delay(650); assertEquals(count, repo.samples.value.size)
            withContext(Dispatchers.Main) { model.startInference() }
            assertFalse(model.state.value.inferring); assertEquals(0, gateway.inferences)
            assertEquals(0, gateway.uploads)
            assertEquals("debug", settings.config.value.server)
            withContext(Dispatchers.Main) { model.clearError(); model.toggleCollection() }
            delay(100); assertEquals(count, repo.samples.value.size)
            withTimeout(5_000) { repo.samples.first { it.size > count } }
            Unit
        } finally {
            withContext(Dispatchers.Main) { model.setForeground(false); holder.clear() }
            db.close(); context.deleteDatabase(name)
        }
    }

    @Test fun inferenceIsSingleFlightAndLateResultsAfterPauseAreDiscarded(): Unit = runBlocking {
        val name = "test-${UUID.randomUUID()}.db"; val db = database(name)
        val gateway = Gateway(); val deferred = CompletableDeferred<Unit>(); gateway.heldResponse = deferred
        val repo = ScannerRepository(RoomRecordStore(db), gateway)
        val holder = ViewModelStore()
        val model = withContext(Dispatchers.Main) { ScannerViewModel(app, repo, Settings(), Collector(), 200).also { holder.put("test", it) } }
        try {
            connect(model, "http://test.invalid/")
            withContext(Dispatchers.Main) { model.startInference() }
            withTimeout(5_000) { while (gateway.inferences == 0) delay(20) }
            delay(650); assertEquals(1, gateway.inferences)
            withContext(Dispatchers.Main) { model.pause() }
            deferred.complete(Unit); delay(200)
            assertNull(model.state.value.inference); assertTrue(repo.inferences.value.isEmpty())
            assertTrue(repo.samples.value.isEmpty())
        } finally {
            deferred.complete(Unit)
            withContext(Dispatchers.Main) { model.setForeground(false); holder.clear() }
            db.close(); context.deleteDatabase(name)
        }
    }
}
