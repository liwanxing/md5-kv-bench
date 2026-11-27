package dev.md5kv.command;

import dev.md5kv.util.DiskUsage;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.nio.file.Path;
import java.util.concurrent.Callable;

@Command(name = "disk", mixinStandardHelpOptions = true, description = "统计任意目录的逻辑大小及文件类型")
public final class DiskCommand implements Callable<Integer> {
    @Option(names = "--path", required = true, description = "待统计目录")
    private Path path;

    @Override
    public Integer call() throws Exception {
        DiskUsage.measure(path.toAbsolutePath().normalize()).print();
        System.out.println("说明：这是文件逻辑字节数，不等于文件系统分配大小；Linux 可另用 du -sB1 对比。");
        return 0;
    }
}
