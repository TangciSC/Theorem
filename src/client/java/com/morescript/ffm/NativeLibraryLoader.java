package com.morescript.ffm;

import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * FFM 原生库加载器。
 *
 * <h2>与 JNI 加载的差异</h2>
 * JNI 用 {@code System.load(path)} 把库塞进 JVM 的 native library 表，
 * 之后靠 {@code native} 方法名（{@code Java_<包>_<类>_<方法>}）自动绑定 ——
 * 包/类一改名就断，且只能在首次调用时才发现。
 *
 * <p>FFM 用 {@link SymbolLookup#libraryLookup} 拿到符号表，再显式
 * {@link Linker#downcallHandle} 绑定签名。好处是：
 * <ul>
 *   <li>符号名与 Java 方法名解耦（Rust 侧可以叫 {@code morescript_mesh_voxelize}，
 *       Java 侧方法叫什么无所谓）；</li>
 *   <li>签名由 {@link FunctionDescriptor} 显式声明，布局不符会在**绑定阶段**报错，
 *       而不是等到调用；</li>
 *   <li>库缺失/符号缺失可以在初始化时探测并按模块降级。</li>
 * </ul>
 *
 * <h2>生命周期</h2>
 * 符号表用 {@link Arena#global()} 持有 —— 与 JVM 同生命周期，无需释放。
 * 之所以不复用临时 {@code Arena}：{@code MethodHandle} 会长期缓存，
 * 若其底层 lookup 的 Arena 先被关闭，句柄即失效。
 *
 * <p>dll 从 jar 的 {@code /native/} 资源提取到临时文件（与 JNI 版同一份资源），
 * 提取结果按库名缓存，避免重复 IO。
 */
public final class NativeLibraryLoader {

    /** 库名 → 符号表。 */
    private static final Map<String, SymbolLookup> LOOKUPS = new ConcurrentHashMap<>();
    /** 库名 → 失败原因（用于降级判断与诊断）。 */
    private static final Map<String, Throwable> FAILURES = new ConcurrentHashMap<>();
    /** 库名 → 提取出来的临时文件路径。 */
    private static final Map<String, Path> EXTRACTED = new ConcurrentHashMap<>();

    private static final Linker LINKER = Linker.nativeLinker();

    private NativeLibraryLoader() {}

    // ==================================================================
    // 平台相关
    // ==================================================================

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    private static boolean isMac() {
        return System.getProperty("os.name", "").toLowerCase().contains("mac");
    }

    private static String libFileName(String baseName) {
        if (isWindows()) return baseName + ".dll";
        if (isMac()) return "lib" + baseName + ".dylib";
        return "lib" + baseName + ".so";
    }

    // ==================================================================
    // 加载
    // ==================================================================

    /**
     * 取（或建立）某库的符号表。
     *
     * <p>失败不抛异常 —— 调用方据此决定是否回退 Java 实现，
     * 与 JNI 版「加载失败即返回 null」的契约保持一致。
     */
    public static Optional<SymbolLookup> lookup(String baseName) {
        SymbolLookup cached = LOOKUPS.get(baseName);
        if (cached != null) return Optional.of(cached);
        if (FAILURES.containsKey(baseName)) return Optional.empty();

        synchronized (NativeLibraryLoader.class) {
            cached = LOOKUPS.get(baseName);
            if (cached != null) return Optional.of(cached);
            if (FAILURES.containsKey(baseName)) return Optional.empty();

            try {
                Path path = EXTRACTED.computeIfAbsent(baseName, NativeLibraryLoader::extract);
                SymbolLookup sl = SymbolLookup.libraryLookup(path, Arena.global());
                LOOKUPS.put(baseName, sl);
                return Optional.of(sl);
            } catch (Throwable t) {
                FAILURES.put(baseName, t);
                System.err.println("[MoreScript/FFM] 加载 " + baseName + " 失败: " + t);
                return Optional.empty();
            }
        }
    }

    /** 该库是否可用。 */
    public static boolean isAvailable(String baseName) {
        return lookup(baseName).isPresent();
    }

    /** 该库的加载失败原因（未失败或未尝试则为 null）。 */
    public static Throwable failureOf(String baseName) {
        return FAILURES.get(baseName);
    }

    /** 把 jar 内 {@code /native/<file>} 提取到临时文件。 */
    private static Path extract(String baseName) {
        String fileName = libFileName(baseName);
        String resourcePath = "/native/" + fileName;
        try (InputStream in = NativeLibraryLoader.class.getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new IllegalStateException("jar 内未找到原生库资源: " + resourcePath);
            }
            Path tmp = Files.createTempFile(baseName + "_", "_" + fileName);
            Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
            tmp.toFile().deleteOnExit();
            return tmp.toAbsolutePath();
        } catch (Exception e) {
            throw new IllegalStateException("提取 " + resourcePath + " 失败", e);
        }
    }

    // ==================================================================
    // 符号绑定
    // ==================================================================

    /**
     * 解析符号并建立 downcall 句柄。
     *
     * @throws FfmException 库不可用或符号缺失（属于编程/打包错误，应显式暴露）
     */
    public static MethodHandle bind(String baseName, String symbol, FunctionDescriptor descriptor) {
        SymbolLookup sl = lookup(baseName).orElseThrow(() ->
            new FfmException(baseName + "#" + symbol, "原生库不可用", failureOf(baseName)));
        return sl.find(symbol)
            .map(addr -> LINKER.downcallHandle(addr, descriptor))
            .orElseThrow(() -> new FfmException(baseName + "#" + symbol,
                "符号缺失（检查 Rust 侧是否 #[no_mangle] 导出、名称是否拼错）", null));
    }

    /** 尝试解析符号；任一环节失败返回空。 */
    public static Optional<MethodHandle> tryBind(String baseName, String symbol,
                                                 FunctionDescriptor descriptor) {
        try {
            return Optional.of(bind(baseName, symbol, descriptor));
        } catch (Throwable t) {
            return Optional.empty();
        }
    }
}
