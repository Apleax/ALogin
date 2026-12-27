package xyz.apleax.ALogin.Util;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * UNV-02：邮件 HTML 注入修复单测。
 * <p>
 * 覆盖两级：{@link MailUtil#safe(String)} 的逐字符转义（含 & 顺序、null 语义），
 * 以及 {@code buildHtml} 全链路的「占位符值被转义、模板自身标签保留」。
 */
class MailUtilTest {

    @Test
    void safeEscapesInjectionPayloads() {
        assertEquals("&lt;img src=x onerror=alert(1)&gt;",
                MailUtil.safe("<img src=x onerror=alert(1)>"));
        assertEquals("&lt;/pre&gt;&lt;script&gt;alert(1)&lt;/script&gt;",
                MailUtil.safe("</pre><script>alert(1)</script>"));
        assertEquals("&lt;svg onload=alert(1)&gt;",
                MailUtil.safe("<svg onload=alert(1)>"));
        assertEquals("&amp;", MailUtil.safe("&"));
        assertEquals("&quot;", MailUtil.safe("\""));
        assertEquals("&#39;", MailUtil.safe("'"));
        assertEquals("&lt;&gt;", MailUtil.safe("<>"));
    }

    @Test
    void safeEscapesAmpersandFirst() {
        // & 必须先转：否则 "&lt;" 会被转成 "&amp;lt;"，浏览器渲染回 "&lt;" 字样而非 "<"
        assertEquals("&amp;lt;", MailUtil.safe("&lt;"));
        assertEquals("&amp;amp;", MailUtil.safe("&amp;"));
        assertEquals("&amp;quot;", MailUtil.safe("&quot;"));
    }

    @Test
    void safeKeepsPlainTextUnchanged() {
        // 纯数字验证码不受影响
        assertEquals("123456", MailUtil.safe("123456"));
        // 系统生成的 4 位验证码字符集 [0-9a-zA-Z] 不受影响
        assertEquals("Ab3z", MailUtil.safe("Ab3z"));
        // 正常权限节点 key / 中文文案不受影响
        assertEquals("group.admin", MailUtil.safe("group.admin"));
        assertEquals("无变更", MailUtil.safe("无变更"));
        assertEquals("a b (c) / d: e, f. g", MailUtil.safe("a b (c) / d: e, f. g"));
    }

    @Test
    void safeNullBecomesEmpty() {
        assertEquals("", MailUtil.safe(null));
    }

    @Test
    void permissionTemplateWithEscapedPlaceholdersKeepsItsMarkup() throws IOException {
        // 用真实模板 + 真实 safe() 组合验证：模板自身标签保留、注入负载被转义、无法逃逸出 <pre>
        // （buildHtml 只做 source.replace(占位符, safe(值))，与下面的替换逻辑逐行一致）
        File tpl = resolveTemplate("app/src/main/resources/ALogin/email/PermissionChangeNotify.html");
        Assumptions.assumeTrue(tpl != null && tpl.isFile(), "跳过：仓库模板文件不存在");

        String source = Files.readString(tpl.toPath());
        String rendered = source
                .replace("<servername/>", MailUtil.safe("测试服"))
                .replace("<operator/>", MailUtil.safe("<img src=x onerror=alert(1)>"))
                .replace("<target/>", MailUtil.safe("a & b"))
                .replace("<summary/>", MailUtil.safe("</pre><script>alert(1)</script>"))
                .replace("<time/>", MailUtil.safe("2026-12-16 15:00:00"));

        // 模板自身 HTML 标签保留
        assertTrue(rendered.contains("<pre>"), "模板 <pre> 应保留");
        assertTrue(rendered.contains("<strong>"), "模板 <strong> 应保留");
        assertTrue(rendered.contains("class=\"summary-box\""), "模板样式属性应保留");

        // 注入负载被转义为实体
        assertTrue(rendered.contains("&lt;/pre&gt;&lt;script&gt;alert(1)&lt;/script&gt;"),
                "summary 注入应被转义，实际: " + rendered);
        assertTrue(rendered.contains("&lt;img src=x onerror=alert(1)&gt;"),
                "operator 注入应被转义，实际: " + rendered);
        assertTrue(rendered.contains("a &amp; b"), "普通文本中的 & 应被转义");

        // 原始标记不得残留
        assertFalse(rendered.contains("</pre><script>"), "不应残留原始 </pre><script>");
        assertFalse(rendered.contains("<img"), "不应残留原始 <img");
        assertFalse(rendered.contains("<script>"), "不应残留原始 <script>");
    }

    /**
     * surefire 工作目录为 core/，从仓库根或 core/ 两种起点解析模板路径。
     */
    private static File resolveTemplate(String repoRelative) {
        for (String base : new String[]{"../", ""}) {
            File f = new File(base + repoRelative);
            if (f.isFile()) return f;
        }
        return null;
    }
}
