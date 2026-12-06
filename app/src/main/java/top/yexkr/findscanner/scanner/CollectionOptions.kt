package top.yexkr.findscanner.scanner

data class CollectionOptions(
    val intervalSeconds: Int = 5,
    val wifiEnabled: Boolean = true,
    val bluetoothEnabled: Boolean = true
) {
    init {
        require(intervalSeconds in 5..60 && intervalSeconds % 5 == 0) {
            "采样间隔必须为 5–60 秒，步长为 5 秒"
        }
        require(wifiEnabled || bluetoothEnabled) { "请至少选择 Wi-Fi 或蓝牙中的一项" }
    }

    val intervalMs: Long get() = intervalSeconds * 1_000L
}
