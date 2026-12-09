/* 文件职责：封装精确高度瓦片的版本、世界指纹、校验和及压缩格式。 */
package net.shiroha233.roadweaver.persistence.files;

import net.shiroha233.roadweaver.persistence.WorldgenFingerprint;
import net.shiroha233.roadweaver.persistence.files.SparseAccurateTile.Coordinate;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32C;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

/** 文件读取成功后的格式错误返回空，由文件存储隔离损坏瓦片，调用方按缓存未命中重采。 */
final class SparseAccurateTileCodec {
    private static final int STORE_MAGIC = 0x52574153;
    private final WorldgenFingerprint fingerprint;

    SparseAccurateTileCodec(WorldgenFingerprint fingerprint) {
        this.fingerprint = fingerprint;
    }

    byte[] encode(SparseAccurateTile tile) throws IOException {
        byte[] body = tile.encodeBody();
        int checksum = checksum(body);

        ByteArrayOutputStream compressedOutput = new ByteArrayOutputStream(body.length / 2 + 64);
        try (DeflaterOutputStream deflater = new DeflaterOutputStream(compressedOutput)) {
            deflater.write(body);
        }
        byte[] compressedBody = compressedOutput.toByteArray();

        ByteArrayOutputStream raw = new ByteArrayOutputStream(compressedBody.length + 128);
        byte[] fingerprintBytes = fingerprint.namespace().getBytes(StandardCharsets.UTF_8);
        try (DataOutputStream out = new DataOutputStream(raw)) {
            out.writeInt(STORE_MAGIC);
            out.writeInt(fingerprint.schemaVersion());
            out.writeInt(tile.tileX());
            out.writeInt(tile.tileZ());
            out.writeInt(fingerprintBytes.length);
            out.write(fingerprintBytes);
            out.writeInt(tile.presentCount());
            out.writeInt(checksum);
            out.writeInt(compressedBody.length);
            out.write(compressedBody);
        }
        return raw.toByteArray();
    }

    SparseAccurateTile decode(Coordinate expectedTile, byte[] data) {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(data))) {
            if (in.readInt() != STORE_MAGIC) {
                return null;
            }
            if (in.readInt() != fingerprint.schemaVersion()) {
                return null;
            }
            int tileX = in.readInt();
            int tileZ = in.readInt();
            if (tileX != expectedTile.tileX() || tileZ != expectedTile.tileZ()) {
                return null;
            }
            int fingerprintLength = in.readInt();
            if (fingerprintLength < 0 || fingerprintLength > 512) {
                return null;
            }
            byte[] fingerprintBytes = in.readNBytes(fingerprintLength);
            if (fingerprintBytes.length != fingerprintLength) {
                return null;
            }
            if (!fingerprint.namespace().equals(new String(fingerprintBytes, StandardCharsets.UTF_8))) {
                return null;
            }
            int sampleCount = in.readInt();
            if (sampleCount < 0 || sampleCount > SparseAccurateTile.TILE_COLUMN_COUNT) {
                return null;
            }
            int checksum = in.readInt();
            int compressedLength = in.readInt();
            if (compressedLength < 0) {
                return null;
            }
            byte[] compressedBody = in.readNBytes(compressedLength);
            if (compressedBody.length != compressedLength || in.read() != -1) {
                return null;
            }
            byte[] body;
            // 正文由覆盖位图和每列三个int组成，只解压该份文件声明的实际长度。
            int bodyLength = SparseAccurateTile.TILE_COLUMN_COUNT / Byte.SIZE + sampleCount * 3 * Integer.BYTES;
            try (InflaterInputStream inflater = new InflaterInputStream(new ByteArrayInputStream(compressedBody))) {
                body = inflater.readNBytes(bodyLength + 1);
                if (body.length != bodyLength) return null;
            }
            if (checksum(body) != checksum) {
                return null;
            }
            return SparseAccurateTile.decodeBody(expectedTile.tileX(), expectedTile.tileZ(), sampleCount, body);
        } catch (IOException | RuntimeException failure) {
            return null;
        }
    }

    private static int checksum(byte[] body) {
        CRC32C crc32c = new CRC32C();
        crc32c.update(body, 0, body.length);
        return (int) crc32c.getValue();
    }

}
