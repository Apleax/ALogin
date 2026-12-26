package xyz.apleax.ALogin.Service.TwoFactor;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.LuminanceSource;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 二维码必须真实可解码，内容就是生成的 otpauth URI；不是只检查有 PNG 文件头。
 */
class QrCodeServiceTest {
    @Test
    void pngDecodesBackToProvisioningUri() throws Exception {
        String uri = "otpauth://totp/QinServer:player%40example.com?secret=JBSWY3DPEHPK3PXP"
                + "&issuer=QinServer&algorithm=SHA1&digits=6&period=30";
        QrCodeService service = new QrCodeService();
        byte[] png = service.png(uri);
        assertTrue(png.length > 8 && png[0] == (byte) 0x89 && png[1] == 'P' && png[2] == 'N' && png[3] == 'G');
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(png));
        int[] pixels = image.getRGB(0, 0, image.getWidth(), image.getHeight(), null, 0, image.getWidth());
        LuminanceSource source = new RGBLuminanceSource(image.getWidth(), image.getHeight(), pixels);
        String decoded = new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(source))).getText();
        assertEquals(uri, decoded);
        String dataUrl = service.dataUrl(uri);
        assertTrue(dataUrl.startsWith("data:image/png;base64,"));
    }

    @Test
    void emptyContentIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new QrCodeService().png(""));
    }
}
