package com.mtcproxy.app

object NativeHttpBridge {
    init {
        System.loadLibrary("mtc-http-bridge")
    }

    @JvmStatic
    external fun raiseFdLimit()

    @JvmStatic
    external fun startBridge(host: String, port: Int, username: String, password: String): Int

    @JvmStatic
    external fun stopBridge()
}
