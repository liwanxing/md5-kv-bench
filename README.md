# md5-kv-bench

Java 17 虚构身份证 MD5 语料生成与 RocksDB 存储基准。只生成格式合法、带校验位的合成测试号码，不表示真实居民、真实签发记录或郑州实际人口全量。

## 构建

要求 JDK 17+、Maven 3.9+。依赖版本已固定在 `pom.xml`：

- Datafaker 2.7.0（Apache-2.0）
- RocksDB JNI 11.8.1
- picocli 4.7.7

```powershell
cd D:\MyCode\md5-kv-bench
mvn -q clean package
```

可执行文件：`target\md5-kv-bench-1.0.0.jar`。

## 1. 生成一批郑州地区码的合成数据

默认使用 14 个郑州地区码、1948-01-01 至 2026-12-31（78 年）的合成出生日期、000-999 顺序码。号码按确定顺序生成，同一批内唯一；不是随机猜测真实人员。

生成 100 万条二进制语料，固定 34 字节/条：

```powershell
java -jar target\md5-kv-bench-1.0.0.jar generate `
  --out data\zhengzhou-1m.bin --count 1000000
```

生成约 5GiB 的 CSV（身份证 + 小写 MD5 Hex，52 字节/条）：

```powershell
java -jar target\md5-kv-bench-1.0.0.jar generate `
  --out data\zhengzhou-5gib.csv --format CSV --target-size 5GiB
```

`5GB` 按 50 亿字节计算，`5GiB` 按 `5 × 2^30` 字节计算。目标体积不能整除记录长度时向下取整，实际大小会略小。程序流式写入，不会把 5GB 数据装入内存。

生成 Datafaker 随机语料：

```powershell
java -jar target\md5-kv-bench-1.0.0.jar generate `
  --out data\random-1m.bin --generator DATAFAKER --seed 42 --count 1000000
```

Datafaker 模式可重放，但不保证唯一；精确容量对照应使用默认 `ZHENGZHOU` 模式。

每个输出都有 `.meta.properties` 元数据和 SHA-256。已有文件默认不会被覆盖，只有显式传入 `--overwrite` 才覆盖。

### 二进制格式

每条连续存放：

```text
18 字节 ASCII 身份证 + 16 字节原始 MD5
```

没有分隔符、换行、字段名或 Hex 编码。CSV 使用 LF，每条为 `18 位身份证,32 位 MD5 Hex\n`。

## 2. 写入 RocksDB 并测量空间

```powershell
java -jar target\md5-kv-bench-1.0.0.jar load `
  --input data\zhengzhou-1m.bin --format BINARY `
  --db data\rocksdb-1m-mixed --compression MIXED --compact
```

`MIXED` 表示普通层 LZ4、最底层 ZSTD。其他值为 `NONE`、`SNAPPY`、`LZ4`、`ZSTD`。

仅做可整体重建的 bulk-load 对照时，可关闭 WAL：

```powershell
java -jar target\md5-kv-bench-1.0.0.jar load `
  --input data\zhengzhou-1m.bin --format BINARY `
  --db data\rocksdb-1m-zstd-nowal --compression ZSTD `
  --disable-wal --bloom-bits 10 --block-size-kb 16 --compact
```

`--disable-wal` 会牺牲崩溃恢复能力，不能用于需要持久性的生产写入。数据库目录必须不存在或为空，程序拒绝覆盖非空目录。

输出包括：

- 加载记录数、耗时和抽样键值校验。
- RocksDB 估计 key 数、SST 大小和待 Compaction 字节。
- 最终目录及 SST、WAL、MANIFEST 等分类逻辑大小。
- 按 `--sample-ms` 周期采样得到的构建目录峰值。

`--compact` 会产生额外临时空间；比较最终大小和构建峰值时应分开记录。采样峰值可能漏掉极短的瞬时峰值，不等同于文件系统级硬上限。

## 3. 点查测试

```powershell
java -jar target\md5-kv-bench-1.0.0.jar read `
  --db data\rocksdb-1m-zstd-nowal --input data\zhengzhou-1m.bin `
  --format BINARY --queries 100000 --warmup 10000 --miss-percent 20
```

输出 QPS 和 p50/p95/p99。该命令预热后在独立进程内测试，不是清操作系统页缓存后的冷读测试。

## 4. 单独统计目录

```powershell
java -jar target\md5-kv-bench-1.0.0.jar disk --path data\rocksdb-1m-zstd-nowal
```

Windows 下显示文件逻辑字节数；实际分配大小受 NTFS 簇等影响。Linux 可同时执行：

```bash
du --apparent-size -s -B1 /path/to/db
du -s -B1 /path/to/db
```

## 建议实验顺序

先用 100 万条验证流程，再做 1000 万和 1 亿条。每种压缩配置使用相同语料和全新数据库目录。5GB 语料只是生成阶段规模；RocksDB 构建还要预留 WAL、Compaction 输出和临时文件空间，不要把 5GB 当成总磁盘需求。

运行测试：

```powershell
mvn test
```
