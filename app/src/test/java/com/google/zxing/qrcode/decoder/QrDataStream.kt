package com.google.zxing.qrcode.decoder

import com.google.zxing.common.BitMatrix

/**
 * Test-only probe into a QR code's raw data stream, BEFORE any segment is interpreted: ZXing's own decoder accepts an
 * ECI header silently, so a round trip cannot tell whether one was written. Lives in ZXing's package to reach its
 * package-private parser.
 */
object QrDataStream {
    /** The code's version number and its data codewords: format read, mask removed, blocks de-interleaved, no EC bytes. */
    fun of(bits: BitMatrix): Pair<Int, ByteArray> {
        val parser = BitMatrixParser(bits)
        val version = parser.readVersion()
        val ec = parser.readFormatInformation().getErrorCorrectionLevel()
        val blocks = DataBlock.getDataBlocks(parser.readCodewords(), version, ec)
        val out = java.io.ByteArrayOutputStream()
        for (b in blocks) out.write(b.getCodewords(), 0, b.getNumDataCodewords())
        return version.versionNumber to out.toByteArray()
    }
}
