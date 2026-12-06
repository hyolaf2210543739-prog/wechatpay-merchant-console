package io.github.wxmc.adapter.persistence.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wxmc.adapter.persistence.support.TestFixtures;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link LocalFileBillStorage} 测试。
 *
 * <p>路径穿越在这里不是"理论风险"：账单文件名同时受渠道返回值与运维上传影响，
 * 一旦能写出 {@code ../../etc/xxx}，就等于给了一个任意文件写入原语。
 * 所以下面的用例把常见绕过姿势逐个钉死。</p>
 */
class LocalFileBillStorageTest {

    @TempDir
    Path tempDir;

    private LocalFileBillStorage storage() {
        return new LocalFileBillStorage(tempDir, TestFixtures.FIXED_CLOCK);
    }

    @Test
    @DisplayName("存取往返：返回相对路径、内容按字节完整保留")
    void storeAndLoadRoundTrip() {
        LocalFileBillStorage storage = storage();
        byte[] content = "out_trade_no,amount\nOT001,100\n包含中文的账单".getBytes(StandardCharsets.UTF_8);

        String storagePath = storage.store("2026-12-05_trade.csv", content, "text/csv");

        assertThat(storagePath).startsWith("2026/12/06/").endsWith("2026-12-05_trade.csv");
        assertThat(Path.of(storagePath).isAbsolute()).as("返回的是相对存储路径").isFalse();
        assertThat(Files.isRegularFile(tempDir.resolve(storagePath))).isTrue();
        assertThat(storage.load(storagePath)).isEqualTo(content);
    }

    @Test
    @DisplayName("路径穿越：../ 被拒（写入与读取两条路径都拦）")
    void rejectsParentDirectoryTraversal() {
        LocalFileBillStorage storage = storage();

        assertThatThrownBy(() -> storage.store("../evil.csv", new byte[] {1}, "text/csv"))
            .isInstanceOf(DomainException.class)
            .hasMessageContaining("..");
        assertThatThrownBy(() -> storage.store("2026/../../evil.csv", new byte[] {1}, "text/csv"))
            .isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> storage.store("..", new byte[] {1}, "text/csv"))
            .isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> storage.load("../../etc/passwd"))
            .isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> storage.load("2026/./12/05/x.csv"))
            .isInstanceOf(DomainException.class)
            .hasMessageContaining(".");
    }

    @Test
    @DisplayName("绝对路径：POSIX 绝对路径、Windows 盘符、家目录简写都被拒绝")
    void rejectsAbsolutePaths() {
        LocalFileBillStorage storage = storage();

        assertThatThrownBy(() -> storage.store("/etc/passwd", new byte[] {1}, "text/csv"))
            .isInstanceOf(DomainException.class)
            .hasMessageContaining("绝对路径");
        assertThatThrownBy(() -> storage.store("C:\\Windows\\evil.csv", new byte[] {1}, "text/csv"))
            .isInstanceOf(DomainException.class)
            .hasMessageContaining("盘符");
        assertThatThrownBy(() -> storage.store("~/evil.csv", new byte[] {1}, "text/csv"))
            .isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> storage.load(Path.of("/tmp/x.csv").toAbsolutePath().toString()))
            .isInstanceOf(DomainException.class);
    }

    @Test
    @DisplayName("非法文件名：空串、空白、控制字符与过长片段都被拒绝")
    void rejectsIllegalNames() {
        LocalFileBillStorage storage = storage();

        assertThatThrownBy(() -> storage.store("", new byte[] {1}, "text/csv"))
            .isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> storage.store("   ", new byte[] {1}, "text/csv"))
            .isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> storage.store("a\u0000b.csv", new byte[] {1}, "text/csv"))
            .isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> storage.store("a\nb.csv", new byte[] {1}, "text/csv"))
            .isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> storage.store("x".repeat(300) + ".csv", new byte[] {1}, "text/csv"))
            .isInstanceOf(DomainException.class)
            .hasMessageContaining("过长");
    }

    @Test
    @DisplayName("同名文件不覆盖：自动加序号，原留痕保留")
    void duplicateNamesDoNotOverwrite() {
        LocalFileBillStorage storage = storage();

        String first = storage.store("bill.csv", "v1".getBytes(StandardCharsets.UTF_8), "text/csv");
        String second = storage.store("bill.csv", "v2".getBytes(StandardCharsets.UTF_8), "text/csv");

        assertThat(second).isNotEqualTo(first);
        assertThat(second).contains("bill-1.csv");
        assertThat(new String(storage.load(first), StandardCharsets.UTF_8)).isEqualTo("v1");
        assertThat(new String(storage.load(second), StandardCharsets.UTF_8)).isEqualTo("v2");
    }

    @Test
    @DisplayName("读取不存在的账单：抛 NOT_FOUND 而不是返回空数组")
    void loadMissingFileFails() {
        LocalFileBillStorage storage = storage();

        assertThatThrownBy(() -> storage.load("2026/12/06/missing.csv"))
            .isInstanceOf(DomainException.class)
            .satisfies(thrown -> assertThat(((DomainException) thrown).code()).isEqualTo(ErrorCodes.NOT_FOUND));
    }

    @Test
    @DisplayName("子目录合法：调用方可以按业务分目录，且仍限制在根目录内")
    void allowsOwnSubdirectoriesInsideBaseDir() {
        LocalFileBillStorage storage = storage();

        String storagePath = storage.store("trade/2026-12-05.csv", "content".getBytes(StandardCharsets.UTF_8),
            "text/csv");

        assertThat(storagePath).contains("2026/12/06/trade/2026-12-05.csv");
        assertThat(storage.load(storagePath)).isEqualTo("content".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("内容为空指针：明确拒绝（避免把 null 悄悄写成空文件）")
    void rejectsNullContent() {
        assertThatThrownBy(() -> storage().store("bill.csv", null, "text/csv"))
            .isInstanceOf(DomainException.class)
            .hasMessageContaining("内容不能为空");
    }

    @Test
    @DisplayName("根目录不存在时自动创建")
    void createsBaseDirectory() {
        Path nested = tempDir.resolve("a/b/c");
        LocalFileBillStorage storage = new LocalFileBillStorage(nested, TestFixtures.FIXED_CLOCK);

        String storagePath = storage.store("bill.csv", new byte[] {7}, "text/csv");

        assertThat(Files.isDirectory(nested)).isTrue();
        assertThat(storage.baseDir()).isEqualTo(nested.toAbsolutePath().normalize());
        assertThat(storage.load(storagePath)).containsExactly((byte) 7);
    }
}
