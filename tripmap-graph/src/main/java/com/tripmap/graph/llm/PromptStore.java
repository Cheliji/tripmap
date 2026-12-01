package com.tripmap.graph.llm;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Prompt 统一加载器（AGENTS.md §6「Prompt 统一管理」定规）。
 *
 * <p>启动时把唯一 prompt 仓库 {@code prompts.md} 读入内存，按 {@code ## [prompt-key]}
 * 分节解析为 key → 文本的映射；节点经 {@link #get(String)} 按 key 取用，
 * key 一律走 {@link PromptKeys} 常量。prompt 调整只改 prompts.md，不动 Java 代码。</p>
 *
 * <p>纯 Java 实现、不注册 Spring Bean（graph 模块零 Spring 依赖），
 * 节点经构造函数注入；缺 key 属开发期错误，快速失败并列出可用 key。</p>
 */
public final class PromptStore {

    private static final Logger log = LoggerFactory.getLogger(PromptStore.class);

    /** 默认 prompt 仓库（classpath 根下唯一文件） */
    public static final String DEFAULT_RESOURCE = "prompts.md";

    /** 分节头：## [prompt-key] */
    private static final Pattern SECTION_HEADER = Pattern.compile("^##\\s*\\[(.+)]\\s*$");

    /** 占位符：{var} */
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{(\\w+)}");

    private final Map<String, String> prompts;

    /** 从 classpath 默认位置加载 prompts.md */
    public PromptStore() {
        this(readResource(DEFAULT_RESOURCE));
    }

    /**
     * 从文本内容构建（测试可直接注入文本，不依赖 classpath 文件）。
     *
     * @param content prompts.md 全文
     */
    public PromptStore(String content) {
        this.prompts = parse(content);
        log.info("PromptStore 加载完成，共 {} 个 prompt：{}", prompts.size(), prompts.keySet());
    }

    /**
     * 按 key 取 prompt 原文。
     *
     * @throws IllegalStateException key 不存在（开发期错误，快速失败）
     */
    public String get(String key) {
        String prompt = prompts.get(key);
        if (prompt == null) {
            throw new IllegalStateException(
                    "prompts.md 中不存在 prompt key：" + key + "，可用 key：" + prompts.keySet());
        }
        return prompt;
    }

    /**
     * 按 key 取 prompt 并替换 {@code {var}} 占位符（如支持城市列表等运行期配置）。
     * 未提供的占位符原样保留（由 prompt 作者保证变量名对齐）。
     */
    public String get(String key, Map<String, String> variables) {
        String prompt = get(key);
        var matcher = PLACEHOLDER.matcher(prompt);
        StringBuilder sb = new StringBuilder();
        while (matcher.find()) {
            String replacement = variables.getOrDefault(matcher.group(1), matcher.group());
            matcher.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    /** 全部可用 key（观测/排障用） */
    public Map<String, String> all() {
        return Collections.unmodifiableMap(prompts);
    }

    /** 解析 prompts.md：忽略首个分节头之前的内容（文件头注释），节内容去首尾空白 */
    static Map<String, String> parse(String content) {
        Map<String, String> result = new LinkedHashMap<>();
        String currentKey = null;
        StringBuilder currentBody = new StringBuilder();
        for (String line : content.split("\n", -1)) {
            var matcher = SECTION_HEADER.matcher(line.trim());
            if (matcher.matches()) {
                if (currentKey != null) {
                    result.put(currentKey, currentBody.toString().trim());
                }
                currentKey = matcher.group(1).trim();
                currentBody = new StringBuilder();
            } else if (currentKey != null) {
                currentBody.append(line).append('\n');
            }
        }
        if (currentKey != null) {
            result.put(currentKey, currentBody.toString().trim());
        }
        if (result.isEmpty()) {
            throw new IllegalStateException("prompts.md 未解析出任何 prompt 分节（## [key]）");
        }
        return result;
    }

    private static String readResource(String name) {
        ClassLoader cl = PromptStore.class.getClassLoader();
        try (InputStream in = cl.getResourceAsStream(name)) {
            if (in == null) {
                throw new IllegalStateException("classpath 下未找到 prompt 仓库文件：" + name);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读取 prompt 仓库文件失败：" + name, e);
        }
    }
}
