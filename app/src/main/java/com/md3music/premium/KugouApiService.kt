package com.md3music.premium

import android.util.Log

/**
 * libkugou_server.so（md3Music 的 Rust 酷狗 API 服务器）的 JNI 入口。
 *
 * Rust 端导出的符号固定为 Java_com_md3music_premium_KugouApiService_*，
 * 所以这里的包名与类名必须与上游一致，不能改成 btm.m.auraplayer，
 * 否则 JVM 找不到 native 方法会抛 UnsatisfiedLinkError。
 *
 * 服务器在进程内监听 127.0.0.1 的随机端口，酷狗请求的签名、设备注册、
 * Cookie 组装都在 so 内部完成，Kotlin 侧只发普通 HTTP 请求。
 */
class KugouApiService {

    companion object {
        private const val TAG = "KugouApiService"

        @Volatile
        private var loaded = false

        /** 加载 so；失败时返回 false，调用方走「酷狗不可用」分支而不是崩溃。 */
        fun ensureLoaded(): Boolean {
            if (loaded) return true
            return try {
                System.loadLibrary("kugou_server")
                loaded = true
                true
            } catch (e: UnsatisfiedLinkError) {
                Log.e(TAG, "libkugou_server 加载失败", e)
                false
            }
        }
    }

    /** port 传 0 表示随机端口；返回实际监听端口，0 表示启动失败。 */
    external fun nativeStartNode(port: Int, dataDir: String): Int
    external fun nativeIsNodeRunning(): Boolean
    external fun nativeStopNode()
}
