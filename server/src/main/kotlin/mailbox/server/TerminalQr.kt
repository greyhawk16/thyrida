package mailbox.server

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

/** 터미널에 그리는 QR. 글자 하나에 위아래 두 칸을 담고, 터미널 배경이 어두워도 읽히게 색을 직접 정한다. */
internal fun terminalQr(text: String): String {
    val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 3))
    fun dark(x: Int, y: Int) = y < m.height && m[x, y]
    return (0 until m.height step 2).joinToString("\n") { y ->
        "\u001b[30;107m" + (0 until m.width).joinToString("") { x ->
            when {
                dark(x, y) && dark(x, y + 1) -> "█"
                dark(x, y) -> "▀"
                dark(x, y + 1) -> "▄"
                else -> " "
            }
        } + "\u001b[0m"
    }
}
