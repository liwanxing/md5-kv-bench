package dev.md5kv;

import dev.md5kv.command.DiskCommand;
import dev.md5kv.command.BulkLoadCommand;
import dev.md5kv.command.GenerateCommand;
import dev.md5kv.command.GetCommand;
import dev.md5kv.command.LoadCommand;
import dev.md5kv.command.ReadCommand;
import picocli.CommandLine;
import picocli.CommandLine.Command;

/**
 * 入口。generate 造语料 → load（逐条写入）或 bulkload（批量导入）建 RocksDB 并量体积
 * → read 测批量点查、get 查单条 → disk 单独统计目录大小。本类只做命令分发，不含业务逻辑。
 */
@Command(
        name = "md5-kv-bench",
        mixinStandardHelpOptions = true,
        version = "1.0.0",
        description = "虚构身份证 MD5 语料生成与 RocksDB 存储基准",
        subcommands = {GenerateCommand.class, LoadCommand.class, BulkLoadCommand.class, ReadCommand.class,
                GetCommand.class, DiskCommand.class}
)
public final class Main implements Runnable {
    @Override
    public void run() {
        new CommandLine(this).usage(System.out);
    }

    public static void main(String[] args) {
        System.exit(run(args));
    }

    public static int run(String... args) {
        return new CommandLine(new Main())
                .setCaseInsensitiveEnumValuesAllowed(true)
                .execute(args);
    }
}
