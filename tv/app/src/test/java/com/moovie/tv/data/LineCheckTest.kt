package com.moovie.tv.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LineCheckTest {
    @Test fun errorPagesAreNotVideo() {
        assertTrue(LineCheck.looksLikeText("text/html; charset=utf-8", "<html><body>404</body></html>"))
        assertTrue(LineCheck.looksLikeText("application/json", "{\"code\":403,\"msg\":\"forbidden\"}"))
        assertTrue("没写类型的 JSON 报错", LineCheck.looksLikeText(null, "{\"error\":\"expired\"}"))
        assertTrue(LineCheck.looksLikeText("application/octet-stream", "<?xml version=\"1.0\"?><Error/>"))
        assertTrue("空的", LineCheck.looksLikeText("application/octet-stream", ""))
        assertTrue("全是文字", LineCheck.looksLikeText(null, "Access denied: token expired"))
    }

    @Test fun binaryFilesAreVideo() {
        assertFalse("MP4 开头有 \\0", LineCheck.looksLikeText("application/octet-stream", "\u0000\u0000\u0000\u0018ftypmp42"))
        assertFalse("TS 解码出乱码", LineCheck.looksLikeText(null, "G@\u0011\u0010��"))
    }
}
