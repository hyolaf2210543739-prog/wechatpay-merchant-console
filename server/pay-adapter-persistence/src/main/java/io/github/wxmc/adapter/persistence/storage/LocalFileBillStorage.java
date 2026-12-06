package io.github.wxmc.adapter.persistence.storage;

import io.github.wxmc.application.port.BillStorage;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * 本地磁盘账单存储（对象存储的等价替代，私有化部署默认形态）。
 *
 * <p><b>为什么路径校验必须自己写而不是 {@code Path.normalize()} 一把梭</b>：
 * 账单文件名来自渠道返回与运维上传，属于"外部输入"。{@code normalize()} 只是消掉
 * {@code ..}，如果拼出来的路径仍然落在基目录之外（绝对路径、Windows 盘符、
 * 符号链接指向别处），normalize 是发现不了的。所以这里做三层校验：
 * 逐段拒绝非法片段 → 解析后必须仍在基目录之下 → 读取时再比对真实路径。</p>
 *
 * <p><b>为什么写入要先写临时文件再原子改名</b>：对账任务的下一步会立刻按路径去读这个文件
 * 算 SHA256。若直接原地写，另一个进程/线程可能读到"写了一半"的账单，
 * 于是 SHA256 与库里记录的不一致，被误判为账单被篡改。</p>
 *
 * <p><b>为什么同名文件不覆盖而是加序号</b>：账单原文件是事后复议与监管抽查的依据
 * （企划书 13.2 第 3 步）。同一天重复下载时，前一份的留存不能被后一份悄悄顶掉——
 * 那等于把"证据"变成了"最新一次尝试的结果"。</p>
 */
public final class LocalFileBillStorage implements BillStorage {

    /** 目录按日期分层：单目录文件数过多会让 ext4/xfs 的目录项查找与 ls 都变慢。 */
    private static final DateTimeFormatter DATE_DIRECTORY = DateTimeFormatter.ofPattern("yyyy/MM/dd", Locale.ROOT);
    private static final int MAX_NAME_LENGTH = 200;
    private static final int MAX_DUPLICATE_SUFFIX = 99;
    private static final char POSIX_SEPARATOR = '/';

    private final Path baseDir;
    private final Clock clock;

    /**
     * @param baseDirPath 账单根目录（不存在会自动创建）
     * @param clock       日期分层用的时钟（统一 UTC，与数据库口径一致）
     */
    public LocalFileBillStorage(String baseDirPath, Clock clock) {
        this(Path.of(baseDirPath), clock);
    }

    public LocalFileBillStorage(Path baseDir, Clock clock) {
        if (baseDir == null) {
            throw new IllegalArgumentException("账单存储目录不能为空");
        }
        this.baseDir = baseDir.toAbsolutePath().normalize();
        this.clock = clock;
        ensureDirectory(this.baseDir);
    }

    /**
     * 保存账单原文件。
     *
     * <p>{@code contentType} 在本地实现里不落盘：文件类型信息由 {@code reconcile_bill_file.content_type}
     * 记录（数据库才是唯一事实来源），本地只负责字节。对象存储实现可以用它设置
     * {@code Content-Type} 与 {@code Content-Disposition}。</p>
     *
     * @return 相对存储根目录的路径（POSIX 分隔符），直接写入 {@code reconcile_bill_file.storage_path}
     */
    @Override
    public String store(String fileName, byte[] content, String contentType) {
        if (content == null) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "账单内容不能为空");
        }
        Path target = baseDir.resolve(DATE_DIRECTORY.format(LocalDate.now(clock.withZone(ZoneOffset.UTC))));
        for (String segment : validateSegments(fileName)) {
            target = target.resolve(segment);
        }
        target = uniqueTarget(target.normalize());
        ensureDirectory(target.getParent());
        writeAtomically(target, content);
        return relative(target);
    }

    @Override
    public byte[] load(String storagePath) {
        Path target = resolveForRead(storagePath);
        if (!Files.isRegularFile(target)) {
            throw new DomainException(ErrorCodes.NOT_FOUND, "账单文件不存在: " + safeForMessage(storagePath));
        }
        try {
            return Files.readAllBytes(target);
        } catch (IOException ex) {
            throw new UncheckedIOException("读取账单文件失败: " + safeForMessage(storagePath), ex);
        }
    }

    /** 供运维/测试查看根目录。 */
    public Path baseDir() {
        return baseDir;
    }

    // ------------------------------------------------------------------
    // 路径校验
    // ------------------------------------------------------------------

    /**
     * 把外部传入的文件名拆成安全的路径片段。
     *
     * <p>拒绝清单（每一条都对应一类真实的越权/覆盖事故）：
     * 空串、绝对路径、盘符、{@code ..}、{@code .}、空片段、控制字符、超长片段。</p>
     */
    private static List<String> validateSegments(String rawName) {
        if (rawName == null || rawName.isBlank()) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "账单文件名不能为空");
        }
        if (rawName.indexOf('\0') >= 0) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "账单文件名包含非法字符");
        }
        String normalized = rawName.replace('\\', POSIX_SEPARATOR).trim();
        if (normalized.startsWith("/") || normalized.startsWith("~")) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "账单文件路径必须是相对路径，拒绝绝对路径: " + safeForMessage(rawName));
        }
        if (normalized.length() > 1 && normalized.charAt(1) == ':') {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "账单文件路径不能包含盘符: " + safeForMessage(rawName));
        }
        List<String> segments = new ArrayList<>();
        for (String segment : normalized.split(String.valueOf(POSIX_SEPARATOR))) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                throw new DomainException(ErrorCodes.PARAM_INVALID, "账单文件路径不允许包含 . 或 .. 片段: " + safeForMessage(rawName));
            }
            if (segment.length() > MAX_NAME_LENGTH) {
                throw new DomainException(ErrorCodes.PARAM_INVALID, "账单文件名过长");
            }
            if (hasControlCharacter(segment)) {
                throw new DomainException(ErrorCodes.PARAM_INVALID, "账单文件名包含控制字符");
            }
            segments.add(segment);
        }
        return segments;
    }

    private Path resolveForRead(String storagePath) {
        List<String> segments = validateSegments(storagePath);
        Path candidate = baseDir;
        for (String segment : segments) {
            candidate = candidate.resolve(segment);
        }
        Path normalized = candidate.normalize();
        if (!normalized.startsWith(baseDir)) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "账单文件路径越出存储根目录");
        }
        if (!Files.exists(normalized)) {
            return normalized;
        }
        try {
            // 第三层校验：符号链接可能把路径指到根目录之外
            Path realBase = baseDir.toRealPath();
            Path realTarget = normalized.toRealPath();
            if (!realTarget.startsWith(realBase)) {
                throw new DomainException(ErrorCodes.PARAM_INVALID, "账单文件真实路径越出存储根目录");
            }
            return realTarget;
        } catch (IOException ex) {
            throw new UncheckedIOException("解析账单文件真实路径失败", ex);
        }
    }

    private Path uniqueTarget(Path desired) {
        if (!Files.exists(desired)) {
            return desired;
        }
        java.nio.file.Path fileName = desired.getFileName();
        if (fileName == null) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "账单文件名不合法");
        }
        String name = fileName.toString();
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String extension = dot > 0 ? name.substring(dot) : "";
        for (int index = 1; index <= MAX_DUPLICATE_SUFFIX; index++) {
            Path candidate = desired.resolveSibling(stem + "-" + index + extension);
            if (!Files.exists(candidate)) {
                return candidate;
            }
        }
        // 极端情况：同一天同名文件超过 99 份，用随机后缀避免无限循环
        return desired.resolveSibling(stem + "-" + UUID.randomUUID().toString().substring(0, 8) + extension);
    }

    private static void writeAtomically(Path target, byte[] content) {
        Path temp = target.resolveSibling(target.getFileName() + ".tmp-" + UUID.randomUUID());
        try {
            Files.write(temp, content);
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException atomicUnsupported) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ex) {
            deleteQuietly(temp);
            throw new UncheckedIOException("写入账单文件失败: " + target.getFileName(), ex);
        }
    }

    private static void ensureDirectory(Path directory) {
        if (directory == null) {
            return;
        }
        try {
            Files.createDirectories(directory);
        } catch (IOException ex) {
            throw new UncheckedIOException("创建账单目录失败", ex);
        }
    }

    private String relative(Path target) {
        return baseDir.relativize(target).toString().replace('\\', POSIX_SEPARATOR);
    }

    private static boolean hasControlCharacter(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (value.charAt(i) < 0x20 || value.charAt(i) == 0x7F) {
                return true;
            }
        }
        return false;
    }

    /** 错误信息里不原样回显外部输入（可能被用来注入日志或探测路径）。 */
    private static String safeForMessage(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.length() > 64 ? raw.substring(0, 64) : raw;
        return trimmed.replaceAll("[\\r\\n\\t]", " ");
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // 临时文件清理失败不影响主流程：它不会出现在返回的存储路径里
        }
    }
}
