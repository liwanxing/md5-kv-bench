package dev.md5kv.command;

import dev.md5kv.corpus.IdCardChecksum;
import org.rocksdb.Options;
import org.rocksdb.RocksDB;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.Callable;

/**
 * get：按身份证号查单条。库是 key=MD5、value=身份证，所以先对身份证算 MD5，再用它当 key 去查，
 * 返回库里存的身份证。用于人工验收："我给一个号，看库里有没有、查回来对不对"。
 *
 * <p>也可以用 --md5 直接指定 32 位十六进制 MD5，跳过计算。
 */
@Command(name = "get", mixinStandardHelpOptions = true, description = "按身份证号（或 MD5）查单条，用于人工验收")
public final class GetCommand implements Callable<Integer> {
    private static final HexFormat HEX = HexFormat.of();

    @Option(names = "--db", required = true, description = "已加载的 RocksDB 目录")
    private Path dbPath;

    @Option(names = "--id", description = "18 位身份证号；末位 x 不区分大小写")
    private String id;

    @Option(names = "--md5", description = "32 位十六进制 MD5，与 --id 二选一")
    private String md5Hex;

    @Override
    public Integer call() throws Exception {
        byte[] key = resolveKey();
        RocksDB.loadLibrary();
        try (Options options = new Options(); RocksDB db = RocksDB.openReadOnly(options, dbPath.toAbsolutePath().normalize().toString())) {
            long before = System.nanoTime();
            byte[] value = db.get(key);
            long nanos = System.nanoTime() - before;
            System.out.println("key（MD5）: " + HEX.formatHex(key));
            if (value == null) {
                System.out.println("结果: 库里没有这个 key");
            } else {
                System.out.println("结果: " + new String(value, StandardCharsets.US_ASCII));
            }
            System.out.printf("查询耗时: %.3f ms%n", nanos / 1e6);
            return value == null ? 2 : 0;
        }
    }

    /** 把 --id 或 --md5 变成 16 字节的 key。身份证末位的 x 统一成大写，和语料保持一致。 */
    private byte[] resolveKey() throws Exception {
        if (id != null && md5Hex != null) {
            throw new IllegalArgumentException("--id 与 --md5 只能指定一个");
        }
        if (md5Hex != null) {
            if (!md5Hex.matches("[0-9a-fA-F]{32}")) {
                throw new IllegalArgumentException("--md5 必须是 32 位十六进制");
            }
            return HEX.parseHex(md5Hex);
        }
        if (id == null) {
            throw new IllegalArgumentException("必须指定 --id 或 --md5");
        }
        String normalized = id.trim().toUpperCase();
        if (!normalized.matches("[0-9]{17}[0-9X]")) {
            throw new IllegalArgumentException("--id 必须是 18 位：前 17 位数字，末位数字或 X");
        }
        if (!IdCardChecksum.isValid(normalized)) {
            System.out.println("警告：这个身份证号的校验位不对，库里大概率查不到（语料里的号码校验位都是对的）");
        }
        return MessageDigest.getInstance("MD5").digest(normalized.getBytes(StandardCharsets.US_ASCII));
    }
}
