package xyz.apleax.ALogin.VO;

/**
 * 衣柜皮肤下载内容
 *
 * @param png      64×64 原始皮肤 PNG
 * @param variant  CLASSIC / SLIM，存量迁移行为空
 * @param fileName 建议的下载文件名
 * @author Apleax
 */
public record SkinDownloadVO(byte[] png, String variant, String fileName) {
}
