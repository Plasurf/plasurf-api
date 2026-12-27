package com.plasurf.api.mediaprocessor;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.color.ColorSpace;
import java.awt.color.ICC_Profile;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;
import java.util.zip.DeflaterOutputStream;
import javax.imageio.ImageIO;

/** 테스트 이미지는 여기서 코드로 만든다. 사진 파일은 저장소에 넣지 않는다. */
final class TestImages {

    static final int ORIENTATION_TAG = 0x0112;

    private TestImages() {
    }

    static BufferedImage solid(int width, int height, Color color, int type) {
        BufferedImage image = new BufferedImage(width, height, type);
        Graphics2D graphics = image.createGraphics();
        graphics.setColor(color);
        graphics.fillRect(0, 0, width, height);
        graphics.dispose();
        return image;
    }

    static BufferedImage solid(int width, int height) {
        return solid(width, height, new Color(40, 120, 200), BufferedImage.TYPE_INT_RGB);
    }

    /** 왼쪽 위, 오른쪽 위, 왼쪽 아래, 오른쪽 아래 순서의 색 네 칸 */
    static BufferedImage quadrants(int width, int height, Color... colors) {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        for (int i = 0; i < 4; i++) {
            graphics.setColor(colors[i]);
            graphics.fillRect(i % 2 * width / 2, i / 2 * height / 2, width / 2, height / 2);
        }
        graphics.dispose();
        return image;
    }

    static byte[] encode(BufferedImage image, String format) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (!ImageIO.write(image, format, out)) {
                throw new IllegalStateException(format);
            }
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static BufferedImage decode(byte[] file) {
        try {
            return ImageIO.read(new ByteArrayInputStream(file));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static byte[] png(int width, int height) {
        return encode(solid(width, height), "png");
    }

    static byte[] jpeg(int width, int height) {
        return encode(solid(width, height), "jpg");
    }

    /** IHDR 바로 뒤에 청크를 끼운다. 서명 8바이트 + IHDR 25바이트다. */
    static byte[] pngWith(byte[] png, byte[]... chunks) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(png, 0, 33);
        for (byte[] chunk : chunks) {
            out.writeBytes(chunk);
        }
        out.write(png, 33, png.length - 33);
        return out.toByteArray();
    }

    static byte[] chunk(String type, byte[] data) {
        CRC32 crc = new CRC32();
        crc.update(type.getBytes(StandardCharsets.US_ASCII));
        crc.update(data);
        return ByteBuffer.allocate(12 + data.length)
                .putInt(data.length)
                .put(type.getBytes(StandardCharsets.US_ASCII))
                .put(data)
                .putInt((int) crc.getValue())
                .array();
    }

    /** 머리 정보만 있는 PNG. 픽셀을 풀기 전에 거르는지 볼 때 쓴다. */
    static byte[] pngHeaderOnly(int width, int height) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(png(1, 1), 0, 8);
        out.writeBytes(chunk("IHDR", ByteBuffer.allocate(13).putInt(width).putInt(height)
                .put(new byte[] {8, 2, 0, 0, 0}).array()));
        return out.toByteArray();
    }

    /** 두 장짜리 APNG. 첫 장은 원래 IDAT이고 둘째 장은 같은 내용의 fdAT다. */
    static byte[] apng(int width, int height) {
        byte[] still = png(width, height);
        ByteArrayOutputStream idat = new ByteArrayOutputStream();
        for (int at = 33; at < still.length;) {
            int length = ByteBuffer.wrap(still, at, 4).getInt();
            if (new String(still, at + 4, 4, StandardCharsets.US_ASCII).equals("IDAT")) {
                idat.write(still, at + 8, length);
            }
            at += 12 + length;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(still, 0, 33);
        out.writeBytes(chunk("acTL", ByteBuffer.allocate(8).putInt(2).putInt(0).array()));
        out.writeBytes(chunk("fcTL", frameControl(0, width, height)));
        out.writeBytes(chunk("IDAT", idat.toByteArray()));
        out.writeBytes(chunk("fcTL", frameControl(1, width, height)));
        out.writeBytes(chunk("fdAT", ByteBuffer.allocate(4 + idat.size()).putInt(2).put(idat.toByteArray()).array()));
        out.writeBytes(chunk("IEND", new byte[0]));
        return out.toByteArray();
    }

    private static byte[] frameControl(int sequence, int width, int height) {
        return ByteBuffer.allocate(26).putInt(sequence).putInt(width).putInt(height).putInt(0).putInt(0)
                .putShort((short) 1).putShort((short) 10).put((byte) 0).put((byte) 0).array();
    }

    /** JPEG의 SOI 바로 뒤에 세그먼트를 끼운다. */
    static byte[] jpegWith(byte[] jpeg, int marker, byte[] data) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(jpeg, 0, 2);
        out.write(0xff);
        out.write(marker);
        out.write((data.length + 2) >> 8);
        out.write(data.length + 2);
        out.writeBytes(data);
        out.write(jpeg, 2, jpeg.length - 2);
        return out.toByteArray();
    }

    /** 촬영 방향, 카메라 이름, GPS 위도가 든 EXIF(APP1) */
    static byte[] exif(int orientation, String make) {
        byte[] name = (make + "\0").getBytes(StandardCharsets.US_ASCII);
        int entries = 3;
        int nameAt = 8 + 2 + entries * 12 + 4;
        int gpsAt = nameAt + name.length + (name.length & 1);
        int latitudeAt = gpsAt + 2 + 2 * 12 + 4;
        ByteBuffer tiff = ByteBuffer.allocate(latitudeAt + 24).order(ByteOrder.BIG_ENDIAN);
        tiff.put("MM".getBytes()).putShort((short) 42).putInt(8);
        tiff.putShort((short) entries);
        entry(tiff, 0x010f, 2, name.length, nameAt);
        entry(tiff, ORIENTATION_TAG, 3, 1, orientation << 16);
        entry(tiff, 0x8825, 4, 1, gpsAt);
        tiff.putInt(0);
        tiff.put(name);
        tiff.position(gpsAt);
        tiff.putShort((short) 2);
        entry(tiff, 0x0001, 2, 2, 'N' << 24);
        entry(tiff, 0x0002, 5, 3, latitudeAt);
        tiff.putInt(0);
        for (int value : new int[] {37, 1, 33, 1, 58, 1}) {
            tiff.putInt(value);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes("Exif\0\0".getBytes(StandardCharsets.US_ASCII));
        out.writeBytes(tiff.array());
        return out.toByteArray();
    }

    private static void entry(ByteBuffer tiff, int tag, int type, int count, int value) {
        tiff.putShort((short) tag).putShort((short) type).putInt(count).putInt(value);
    }

    /** 선형 RGB 색 프로필. sRGB와 달라 변환했는지가 픽셀 값에 드러난다. */
    static byte[] linearProfile() {
        return ICC_Profile.getInstance(ColorSpace.CS_LINEAR_RGB).getData();
    }

    static byte[] iccChunk(byte[] profile) {
        try {
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            data.writeBytes("test\0\0".getBytes(StandardCharsets.US_ASCII));
            try (DeflaterOutputStream deflate = new DeflaterOutputStream(data)) {
                deflate.write(profile);
            }
            return chunk("iCCP", data.toByteArray());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static byte[] iccSegment(byte[] profile) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            out.writeBytes("ICC_PROFILE\0");
            out.write(1);
            out.write(1);
            out.write(profile);
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** RIFF 안의 청크 이름 */
    static List<String> webpChunks(byte[] webp) {
        ByteBuffer file = ByteBuffer.wrap(webp).order(ByteOrder.LITTLE_ENDIAN);
        List<String> types = new ArrayList<>();
        for (int at = 12; at + 8 <= webp.length;) {
            types.add(new String(webp, at, 4, StandardCharsets.US_ASCII));
            int size = file.getInt(at + 4);
            at += 8 + size + (size & 1);
        }
        return types;
    }
}
