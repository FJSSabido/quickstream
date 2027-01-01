package com.quickstream.app

import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import org.junit.Assert.assertEquals
import org.junit.Test

class QrTest {
    /** Lo pinta a 6 píxeles por módulo, con margen, y lo lee como una cámara. [cover]: parte del centro tapada. */
    private fun read(text: String, ecc: ErrorCorrectionLevel, cover: Double = 0.0, pure: Boolean = false): String {
        val m = QrUtils.modules(text, ecc)
        val cell = 6
        val size = (m.width + 8) * cell
        val hide = m.width * cover / 2
        val px = IntArray(size * size) { i ->
            val x = (i % size) / cell - 4
            val y = (i / size) / cell - 4
            val covered = Math.abs(x + .5 - m.width / 2.0) < hide && Math.abs(y + .5 - m.width / 2.0) < hide
            if (!covered && x in 0 until m.width && y in 0 until m.height && m.get(x, y) == 1.toByte()) 0xFF2A1450.toInt() else 0xFFF2EAFF.toInt()
        }
        return QRCodeReader().decode(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(size, size, px))),
            if (pure) mapOf(DecodeHintType.PURE_BARCODE to true) else mapOf(DecodeHintType.TRY_HARDER to true)).text
    }

    @Test fun `se lee lo que se ha puesto`() {
        for (t in listOf("https://ejemplo.com/v/abcd-1234", "https://ejemplo.com/amigo/abc#n=Mar%C3%ADa", "Ñandú 👋")) {
            for (e in ErrorCorrectionLevel.values()) assertEquals(t, read(t, e, pure = true))
        }
    }

    @Test fun `con el logo en el centro se sigue leyendo`() {
        val t = "https://ejemplo.com/v/abcd-1234-efgh-5678"
        assertEquals(t, read(t, ErrorCorrectionLevel.H, cover = 0.21))
    }
}
