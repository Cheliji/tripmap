package com.tripmap.server.config;

import ch.qos.logback.core.FileAppender;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;

/**
 * 带 UTF-8 BOM 的文件 Appender（全链路测试日志落盘用）。
 *
 * <p>logback 的 {@code <charset>UTF-8</charset>} 只保证字节按 UTF-8 写，不写 BOM（文件头
 * EF BB BF）。中文 Windows 上 IDEA 对无 BOM 的 .log 文件默认按 GBK 解码，导致中文乱码。
 * 本类在首次写入前先输出 UTF-8 BOM，编辑器/IDE 即可可靠识别为 UTF-8。</p>
 *
 * <p>配置：把 logback-spring.xml 中 SiftingAppender 内的
 * {@code FileAppender} 类名替换为本类，其余（file/append/encoder）保持不变。</p>
 */
public class Utf8BomFileAppender<E> extends FileAppender<E> {

    private static final Logger log = LoggerFactory.getLogger(Utf8BomFileAppender.class);

    /** UTF-8 BOM（EF BB BF） */
    private static final byte[] UTF8_BOM = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};

    private boolean bomWritten = false;

    @Override
    protected void append(E eventObject) {
        writeBomOnce();
        super.append(eventObject);
    }

    /** 首次写入前补 BOM（每个文件只写一次，追加模式也只在文件头） */
    private synchronized void writeBomOnce() {
        if (bomWritten) {
            return;
        }
        bomWritten = true;
        try {
            getOutputStream().write(UTF8_BOM);
        } catch (IOException e) {
            log.warn("写入 UTF-8 BOM 失败（不影响日志正文，仅影响 IDE 自动识别）", e);
        }
    }
}
