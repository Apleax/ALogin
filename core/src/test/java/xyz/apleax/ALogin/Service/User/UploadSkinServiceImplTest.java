package xyz.apleax.ALogin.Service.User;

import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * UNV-07：皮肤上传校验改为 PNG 完整解码 + 规范化重编码（净化字节进入查重/入库/出站）。
 * <p>
 * 样本字节来自 {@code TestServer/testrun-20261216/b6-ext/samples/}，
 * 复制于 {@code core/src/test/resources/skinsamples/}（与 samples-meta.json 中 sha256 对应）。
 */
class UploadSkinServiceImplTest {

    private static byte[] sample(String name) {
        try (InputStream in = UploadSkinServiceImplTest.class.getResourceAsStream("/skinsamples/" + name)) {
            assertNotNull(in, "测试样本缺失: " + name);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            in.transferTo(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new AssertionError("读取测试样本失败: " + name, e);
        }
    }

    /**
     * 不可解析样本 → decodeSkinPng 返回 null，对应 uploadSkin 抛 SKIN_TYPE_UNSUPPORTED。
     * 覆盖：截断 PNG（仅 IHDR / IDAT 不完整）、纯文本改名、GIF/JPEG/BMP 改名。
     */
    @Test
    void rejectsTruncatedAndRenamedSamples() {
        assertNull(UploadSkinServiceImpl.decodeSkinPng(sample("truncated_ihdr.png")), "仅 33B IHDR 应拒绝");
        assertNull(UploadSkinServiceImpl.decodeSkinPng(sample("truncated.png")), "IDAT 截断应拒绝");
        assertNull(UploadSkinServiceImpl.decodeSkinPng(sample("text.png")), "纯文本改名应拒绝");
        assertNull(UploadSkinServiceImpl.decodeSkinPng(sample("gif64_as_png.png")), "GIF 改名应拒绝");
        assertNull(UploadSkinServiceImpl.decodeSkinPng(sample("jpeg64_as_png.png")), "JPEG 改名应拒绝");
        assertNull(UploadSkinServiceImpl.decodeSkinPng(sample("bmp64_as_png.png")), "BMP 改名应拒绝");
    }

    /**
     * polyglot 样本能完整解码（PNG 结构合法），但重编码输出丢弃尾缀：
     * 输出长度显著小于输入，且不含 zip 本地文件头签名 / HTML 标签。
     */
    @Test
    void acceptsPolyglotButStripsAppendedPayload() {
        byte[] zip = sample("polyglot_zip.png");
        BufferedImage zipImage = UploadSkinServiceImpl.decodeSkinPng(zip);
        assertNotNull(zipImage, "合法 PNG + zip 尾缀应可完整解码");
        assertTrue(UploadSkinServiceImpl.isSkinDimensionValid(zipImage), "应为 64x64");
        byte[] zipNorm = UploadSkinServiceImpl.encodeSkinPng(zipImage);
        assertNotNull(zipNorm);
        assertTrue(zipNorm.length < zip.length,
                "zip 尾缀应被丢弃: 输出 " + zipNorm.length + " 不小于输入 " + zip.length);
        assertFalse(containsBytes(zipNorm, new byte[]{0x50, 0x4B, 0x03, 0x04}), "输出不应含 zip 本地文件头签名");
        BufferedImage zipRound = UploadSkinServiceImpl.decodeSkinPng(zipNorm);
        assertNotNull(zipRound, "净化字节应仍是完整 PNG");
        assertEquals(64, zipRound.getWidth());
        assertEquals(64, zipRound.getHeight());

        byte[] html = sample("polyglot_html.png");
        BufferedImage htmlImage = UploadSkinServiceImpl.decodeSkinPng(html);
        assertNotNull(htmlImage, "合法 PNG + html 尾缀应可完整解码");
        byte[] htmlNorm = UploadSkinServiceImpl.encodeSkinPng(htmlImage);
        assertNotNull(htmlNorm);
        assertTrue(htmlNorm.length < html.length,
                "html 尾缀应被丢弃: 输出 " + htmlNorm.length + " 不小于输入 " + html.length);
        String htmlText = new String(htmlNorm, StandardCharsets.ISO_8859_1);
        assertFalse(htmlText.contains("<html"), "输出不应含 html 尾缀");
        assertFalse(htmlText.contains("<script"), "输出不应含 html 尾缀");
    }

    /**
     * 重编码前后像素级一致（RGBA 逐点），即净化不改变渲染语义、不丢透明通道。
     */
    @Test
    void normalizationIsPixelLossless() {
        BufferedImage before = UploadSkinServiceImpl.decodeSkinPng(sample("valid64.png"));
        assertNotNull(before, "valid64.png 应可完整解码");
        assertEquals(64, before.getWidth());
        assertEquals(64, before.getHeight());

        byte[] normalized = UploadSkinServiceImpl.encodeSkinPng(before);
        assertNotNull(normalized);
        BufferedImage after = UploadSkinServiceImpl.decodeSkinPng(normalized);
        assertNotNull(after, "净化字节应可再次完整解码");

        int mismatches = 0;
        for (int y = 0; y < 64; y++) {
            for (int x = 0; x < 64; x++) {
                if (before.getRGB(x, y) != after.getRGB(x, y)) mismatches++;
            }
        }
        assertEquals(0, mismatches, "重编码前后像素应逐点一致");
    }

    /**
     * 尺寸非 64x64 的合法 PNG 可解码但过不了尺寸门，对应 uploadSkin 抛 SKIN_DIMENSION_INVALID。
     */
    @Test
    void dimensionGateRejectsNon64x64() {
        BufferedImage w32 = UploadSkinServiceImpl.decodeSkinPng(sample("w32h64.png"));
        assertNotNull(w32);
        assertEquals(32, w32.getWidth());
        assertFalse(UploadSkinServiceImpl.isSkinDimensionValid(w32), "32x64 应过不了尺寸门");

        BufferedImage h65 = UploadSkinServiceImpl.decodeSkinPng(sample("w64h65.png"));
        assertNotNull(h65);
        assertEquals(65, h65.getHeight());
        assertFalse(UploadSkinServiceImpl.isSkinDimensionValid(h65), "64x65 应过不了尺寸门");

        BufferedImage w65 = UploadSkinServiceImpl.decodeSkinPng(sample("w65h64.png"));
        assertNotNull(w65);
        assertEquals(65, w65.getWidth());
        assertFalse(UploadSkinServiceImpl.isSkinDimensionValid(w65), "65x64 应过不了尺寸门");

        assertTrue(UploadSkinServiceImpl.isSkinDimensionValid(
                UploadSkinServiceImpl.decodeSkinPng(sample("valid64.png"))), "64x64 应通过尺寸门");
    }

    private static boolean containsBytes(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) continue outer;
            }
            return true;
        }
        return false;
    }
}
