package com.plasurf.api.mediaprocessor;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.mediaprocessor.ConversionResult.Converted;
import com.plasurf.api.mediaprocessor.ConversionResult.Failure;
import com.plasurf.api.mediaprocessor.ConversionResult.Rejected;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.containers.BindMode;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.images.builder.ImageFromDockerfile;

/**
 * 운영 이미지와 같은 단계(Dockerfile의 image-tools)의 libvips로 확인한다. Docker가 없으면 건너뛰지 않고 실패한다.
 * 근거: plasurf-docs policies/product-policy.md "이미지 업로드와 변환"
 */
@DisplayName("이미지 변환")
class ImageConverterTest {

    private static final Color RED = new Color(220, 30, 30);
    private static final Color GREEN = new Color(30, 200, 30);
    private static final Color BLUE = new Color(30, 30, 220);
    private static final Color YELLOW = new Color(230, 230, 30);
    private static final Duration LIMIT = Duration.ofSeconds(60);

    private static Path work;
    private static GenericContainer<?> tools;
    private static ImageConverter converter;

    @BeforeAll
    static void startTools() throws IOException {
        work = Files.createTempDirectory("image-converter-test").toRealPath();
        tools = new GenericContainer<>(new ImageFromDockerfile()
                .withFileFromPath("Dockerfile", Path.of("Dockerfile"))
                .withTarget("image-tools"))
                // 변환기가 쓰는 임시 폴더가 컨테이너 안에서도 같은 경로로 보이게 한다.
                .withFileSystemBind(work.toString(), work.toString(), BindMode.READ_WRITE)
                .withCommand("sleep", "infinity");
        tools.start();
        converter = new ImageConverter(List.of("docker", "exec", tools.getContainerId()), work);
    }

    @AfterAll
    static void stopTools() throws IOException {
        if (tools != null) {
            tools.stop();
        }
        if (work != null) {
            try (Stream<Path> paths = Files.walk(work)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            }
        }
    }

    @AfterEach
    void leavesNoTemporaryFiles() throws IOException {
        try (Stream<Path> left = Files.list(work)) {
            assertThat(left.filter(path -> path.getFileName().toString().startsWith("image-"))).isEmpty();
        }
    }

    @Nested
    @DisplayName("받는 형식")
    class Formats {

        /** 변환기는 신고한 형식을 받지 않는다. 내용이 셋 중 하나면 성공한다. */
        @ParameterizedTest
        @ValueSource(strings = {"jpg", "png", "webp"})
        @DisplayName("JPEG, PNG, WebP는 내용만 보고 WebP로 바꾼다")
        void converts(String format) {
            byte[] source = format.equals("webp") ? webp(TestImages.png(64, 32)) : TestImages.encode(TestImages.solid(64, 32), format);

            Converted result = converted(source);

            assertThat(ImageFormat.detect(result.content())).contains(ImageFormat.WEBP);
            assertThat(List.of(result.width(), result.height())).containsExactly(64, 32);
        }

        @Test
        @DisplayName("무손실 WebP와 흑백 PNG도 바꾼다")
        void otherVariants() {
            byte[] lossless = make(TestImages.png(40, 30), "png", "webp", "vips", "webpsave", "--lossless");
            byte[] gray = TestImages.encode(
                    TestImages.solid(40, 30, Color.GRAY, BufferedImage.TYPE_BYTE_GRAY), "png");

            assertThat(converted(lossless).width()).isEqualTo(40);
            assertThat(pixel(converted(gray), 10, 10).getRed()).isBetween(100, 160);
        }

        @Test
        @DisplayName("움직이는 WebP는 받지 않는다")
        void animatedWebp() {
            byte[] frames = TestImages.encode(TestImages.quadrants(32, 64, RED, GREEN, BLUE, YELLOW), "png");
            byte[] animated = make(frames, "png", "webp", "vips", "webpsave", "--page-height", "32");
            assertThat(TestImages.webpChunks(animated)).contains("ANMF");

            assertRejected(animated, Failure.UNSUPPORTED_TYPE);
        }

        @Test
        @DisplayName("APNG는 받지 않는다")
        void animatedPng() {
            assertRejected(TestImages.apng(32, 32), Failure.UNSUPPORTED_TYPE);
        }
    }

    @Nested
    @DisplayName("풀 수 없는 파일")
    class Broken {

        @ParameterizedTest
        @ValueSource(strings = {"jpg", "png", "webp"})
        @DisplayName("중간에서 잘린 파일은 처리 실패다")
        void truncated(String format) {
            BufferedImage image = TestImages.quadrants(600, 400, RED, GREEN, BLUE, YELLOW);
            byte[] whole = format.equals("webp")
                    ? webp(TestImages.encode(image, "png"))
                    : TestImages.encode(image, format);

            assertRejected(Arrays.copyOf(whole, whole.length / 2), Failure.PROCESSING_FAILED);
        }

        @Test
        @DisplayName("머리 정보 뒤가 망가진 파일은 처리 실패다")
        void garbageBody() {
            byte[] png = TestImages.png(100, 100);
            Arrays.fill(png, 45, png.length - 12, (byte) 0x5a);

            assertRejected(png, Failure.PROCESSING_FAILED);
        }
    }

    @Nested
    @DisplayName("상한")
    class Limits {

        @Test
        @DisplayName("파일이 20MiB와 같으면 바꾼다")
        void maxBytes() {
            byte[] source = Arrays.copyOf(TestImages.jpeg(64, 64), ImageConverter.MAX_SOURCE_BYTES);

            assertThat(converted(source).width()).isEqualTo(64);
        }

        @Test
        @DisplayName("픽셀 수가 50,000,000과 같으면 바꾼다")
        void maxPixels() {
            byte[] source = TestImages.encode(
                    TestImages.solid(10_000, 5_000, Color.GRAY, BufferedImage.TYPE_BYTE_GRAY), "png");

            Converted result = converted(source);

            assertThat(List.of(result.width(), result.height())).containsExactly(2048, 1024);
        }

        @ParameterizedTest
        @CsvSource({"2048,20,2048,20", "2049,20,2048,20", "20,2048,20,2048", "20,2049,20,2048", "64,48,64,48"})
        @DisplayName("긴 변이 2,048px를 넘을 때만 줄인다")
        void resize(int width, int height, int expectedWidth, int expectedHeight) {
            Converted result = converted(TestImages.png(width, height));

            assertThat(List.of(result.width(), result.height())).containsExactly(expectedWidth, expectedHeight);
        }
    }

    @Nested
    @DisplayName("방향과 색")
    class OrientationAndColor {

        /** 저장된 모서리 R(왼쪽 위) G(오른쪽 위) B(왼쪽 아래) Y(오른쪽 아래)가 EXIF 방향대로 보이는 위치 */
        @ParameterizedTest
        @CsvSource({
            "1,64,32,RGBY", "2,64,32,GRYB", "3,64,32,YBGR", "4,64,32,BYRG",
            "5,32,64,RBGY", "6,32,64,BRYG", "7,32,64,YGBR", "8,32,64,GYRB"
        })
        @DisplayName("EXIF 방향 8가지대로 돌려서 저장한다")
        void orientation(int orientation, int width, int height, String corners) {
            byte[] stored = TestImages.encode(TestImages.quadrants(64, 32, RED, GREEN, BLUE, YELLOW), "jpg");

            Converted result = converted(TestImages.jpegWith(stored, 0xe1, TestImages.exif(orientation, "camera")));

            assertThat(List.of(result.width(), result.height())).containsExactly(width, height);
            assertThat(corners(result)).isEqualTo(corners);
        }

        @Test
        @DisplayName("돌리면서 줄여도 방향이 맞다")
        void rotateAndResize() {
            byte[] stored = TestImages.encode(TestImages.quadrants(3000, 1000, RED, GREEN, BLUE, YELLOW), "jpg");

            Converted result = converted(TestImages.jpegWith(stored, 0xe1, TestImages.exif(6, "camera")));

            assertThat(List.of(result.width(), result.height())).containsExactly(683, 2048);
            assertThat(corners(result)).isEqualTo("BRYG");
        }

        @ParameterizedTest
        @ValueSource(strings = {"png", "jpg"})
        @DisplayName("다른 색 프로필이 든 이미지는 sRGB로 바꾼다")
        void convertsProfile(String format) {
            BufferedImage gray = TestImages.solid(64, 64, new Color(128, 128, 128), BufferedImage.TYPE_INT_RGB);
            byte[] plain = TestImages.encode(gray, format);
            byte[] linear = format.equals("png")
                    ? TestImages.pngWith(plain, TestImages.iccChunk(TestImages.linearProfile()))
                    : TestImages.jpegWith(plain, 0xe2, TestImages.iccSegment(TestImages.linearProfile()));

            // 선형 RGB의 128은 sRGB에서 188이다.
            assertThat(pixel(converted(linear), 30, 30).getRed()).isBetween(183, 193);
            assertThat(pixel(converted(plain), 30, 30).getRed()).isBetween(123, 133);
        }

        @ParameterizedTest
        @ValueSource(strings = {"png", "jpg"})
        @DisplayName("색 프로필이 깨졌으면 sRGB로 보고 바꾼다")
        void brokenProfile(String format) {
            byte[] plain = TestImages.encode(
                    TestImages.solid(64, 64, new Color(128, 128, 128), BufferedImage.TYPE_INT_RGB), format);
            byte[] garbage = "not a color profile".repeat(20).getBytes(StandardCharsets.US_ASCII);
            byte[] broken = format.equals("png")
                    ? TestImages.pngWith(plain, TestImages.iccChunk(garbage))
                    : TestImages.jpegWith(plain, 0xe2, TestImages.iccSegment(garbage));

            assertThat(pixel(converted(broken), 30, 30).getRed()).isBetween(123, 133);
        }

        @ParameterizedTest
        @ValueSource(strings = {"none", "icc"})
        @DisplayName("CMYK JPEG는 색 프로필이 없어도 sRGB로 바꾼다")
        void cmyk(String keep) {
            byte[] red = TestImages.encode(TestImages.solid(64, 64, RED, BufferedImage.TYPE_INT_RGB), "png");
            byte[] cmyk = make(red, "png", "jpg", "vips", "icc_transform", "cmyk");
            if (keep.equals("none")) {
                cmyk = make(cmyk, "jpg", "jpg", "vips", "jpegsave", "--keep", "none");
            }
            assertThat(header(cmyk, "bands")).isEqualTo("4");

            Color color = pixel(converted(cmyk), 30, 30);

            assertThat(color.getRed()).isGreaterThan(170);
            assertThat(color.getGreen()).isLessThan(90);
            assertThat(color.getBlue()).isLessThan(90);
        }
    }

    @Test
    @DisplayName("투명도를 보존한다")
    void keepsTransparency() {
        BufferedImage image = new BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB);
        image.createGraphics().drawImage(TestImages.solid(32, 64, RED, BufferedImage.TYPE_INT_ARGB), 0, 0, null);

        BufferedImage result = decode(converted(TestImages.encode(image, "png")));

        assertThat(new Color(result.getRGB(10, 10), true).getAlpha()).isEqualTo(255);
        assertThat(new Color(result.getRGB(50, 10), true).getAlpha()).isZero();
    }

    @Test
    @DisplayName("위치정보와 그 밖의 메타데이터를 남기지 않는다")
    void removesMetadata() {
        byte[] source = TestImages.jpegWith(TestImages.jpeg(64, 64), 0xe1, TestImages.exif(1, "PlasurfCam"));
        source = TestImages.jpegWith(source, 0xe1,
                "http://ns.adobe.com/xap/1.0/\0<x:xmpmeta>PlasurfXmp</x:xmpmeta>".getBytes(StandardCharsets.US_ASCII));
        source = TestImages.jpegWith(source, 0xfe, "PlasurfComment".getBytes(StandardCharsets.US_ASCII));
        source = TestImages.jpegWith(source, 0xe2, TestImages.iccSegment(TestImages.linearProfile()));
        assertThat(header(source, "exif-ifd3-GPSLatitude")).startsWith("37/1");

        Converted result = converted(source);

        assertThat(TestImages.webpChunks(result.content())).doesNotContain("EXIF", "XMP ", "ICCP");
        assertThat(new String(result.content(), StandardCharsets.ISO_8859_1))
                .doesNotContain("PlasurfCam", "PlasurfXmp", "PlasurfComment");
    }

    private static Converted converted(byte[] source) {
        ConversionResult result = converter.convert(source, LIMIT);
        assertThat(result).isInstanceOf(Converted.class);
        return (Converted) result;
    }

    private static void assertRejected(byte[] source, Failure failure) {
        assertThat(converter.convert(source, LIMIT)).isEqualTo(new Rejected(failure));
    }

    /** 컨테이너의 libvips로 테스트 입력을 만들거나 결과를 읽는다. command 뒤에 입력, 출력, options를 붙인다. */
    private static byte[] make(byte[] source, String from, String to, String program, String operation, String... options) {
        try {
            Path input = Files.write(Files.createTempFile(work, "test-", "." + from), source);
            Path output = Files.createTempFile(work, "test-", "." + to);
            String[] command = Stream.concat(
                    Stream.of(program, operation, input.toString(), output.toString()), Arrays.stream(options))
                    .toArray(String[]::new);
            run(command);
            byte[] made = Files.readAllBytes(output);
            Files.delete(input);
            Files.delete(output);
            return made;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static byte[] webp(byte[] png) {
        return make(png, "png", "webp", "vips", "copy");
    }

    private static String header(byte[] source, String field) {
        try {
            Path input = Files.write(Files.createTempFile(work, "test-", ".jpg"), source);
            String value = run("vipsheader", "-f", field, input.toString());
            Files.delete(input);
            return value.strip();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String run(String... command) {
        try {
            ExecResult result = tools.execInContainer(command);
            assertThat(result.getExitCode()).as(result.getStderr()).isZero();
            return result.getStdout();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Java는 WebP를 읽지 못해 PNG로 바꿔 읽는다. */
    private static BufferedImage decode(Converted result) {
        return TestImages.decode(make(result.content(), "webp", "png", "vips", "copy"));
    }

    private static Color pixel(Converted result, int x, int y) {
        return new Color(decode(result).getRGB(x, y));
    }

    /** 왼쪽 위, 오른쪽 위, 왼쪽 아래, 오른쪽 아래의 색 이름 */
    private static String corners(Converted result) {
        BufferedImage image = decode(result);
        int right = image.getWidth() - 5;
        int bottom = image.getHeight() - 5;
        return Stream.of(new int[] {4, 4}, new int[] {right, 4}, new int[] {4, bottom}, new int[] {right, bottom})
                .map(point -> name(new Color(image.getRGB(point[0], point[1]))))
                .reduce("", String::concat);
    }

    private static String name(Color color) {
        if (color.getRed() > 128) {
            return color.getGreen() > 128 ? "Y" : "R";
        }
        return color.getGreen() > 128 ? "G" : "B";
    }
}
