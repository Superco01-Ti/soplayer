package app.quarkcinema

/**
 * 播放器本地代理的统一契约。
 *
 * 两个实现：
 * - [LocalMediaProxy]：夸克网盘大文件，Range 字节流 + SimpleCache 并发块缓存
 * - [HlsProxy]：在线 HLS 源，m3u8 分片 URL 重写 + 分片并发预取缓存
 *
 * VlcPlayerScreen 只认这个接口，不关心底层是哪种媒体模型。
 */
interface MediaProxy {
    /** 实际监听端口。0 表示还没起来。 */
    val port: Int
    /** 交给 VLC 的播放地址。 */
    val localUrl: String
    fun start(): Boolean
    fun stop()
}
