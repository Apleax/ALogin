package xyz.apleax.ALogin.Geyser;

import org.geysermc.geyser.api.extension.ExtensionLogger;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 测试用日志收集器: 只记录文本, 供断言用
 *
 * @author Apleax
 */
final class TestExtensionLogger implements ExtensionLogger {
    private final List<String> infos = Collections.synchronizedList(new ArrayList<>());
    private final List<String> warnings = Collections.synchronizedList(new ArrayList<>());
    private final List<String> errors = Collections.synchronizedList(new ArrayList<>());
    private final List<String> debugs = Collections.synchronizedList(new ArrayList<>());

    @Override
    public String prefix() {
        return "[test]";
    }

    @Override
    public void severe(String message) {
        errors.add(message);
    }

    @Override
    public void severe(String message, Throwable throwable) {
        errors.add(message);
    }

    @Override
    public void error(String message) {
        errors.add(message);
    }

    @Override
    public void error(String message, Throwable throwable) {
        errors.add(message);
    }

    @Override
    public void warning(String message) {
        warnings.add(message);
    }

    @Override
    public void info(String message) {
        infos.add(message);
    }

    @Override
    public void debug(String message) {
        debugs.add(message);
    }

    @Override
    public boolean isDebug() {
        return true;
    }

    List<String> infos() {
        return infos;
    }

    List<String> warnings() {
        return warnings;
    }

    List<String> errors() {
        return errors;
    }

    List<String> debugs() {
        return debugs;
    }
}
