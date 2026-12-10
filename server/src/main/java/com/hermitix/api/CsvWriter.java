package com.hermitix.api;

import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * CSV 写出工具（M6 F6.3 资产导出；TASK-034）。
 *
 * <p>文件规范（需求文档系统管理模块「文件规范」条）：
 * <ul>
 *   <li><b>UTF-8 with BOM</b>——Excel 直开兼容（无 BOM 的中文 CSV 在 Excel 里乱码）；</li>
 *   <li><b>首行为字段名</b>；</li>
 *   <li><b>字段内逗号/引号转义</b>——含分隔符/换行/引号的字段整体加双引号、内部引号翻倍；</li>
 *   <li><b>时间列 UTC</b>（G-D06 口径）——写出 ISO-8601 文本。</li>
 * </ul>
 *
 * <p>流式：Writer 常驻，写一行 flush 一次——大批量导出不把全量内容载入内存
 * （需求「流式写出 + 分批拉取，不全量进内存」）。
 */
public final class CsvWriter {

    /** UTF-8 BOM 字节序（Excel 识别标记）。 */
    private static final byte[] UTF8_BOM = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};

    private CsvWriter() {
    }

    /**
     * 打开 CSV 输出流（已写 BOM）。
     *
     * @param out 目标流（不关闭，由调用方管理）
     * @return Writer（UTF-8）
     */
    public static Writer open(OutputStream out) throws IOException {
        out.write(UTF8_BOM);
        return new OutputStreamWriter(out, StandardCharsets.UTF_8);
    }

    /** 写字段名行。 */
    public static void writeHeader(Writer writer, List<String> columns) throws IOException {
        writeRow(writer, columns.stream().map(c -> (Object) c).toList());
    }

    /** 写一行数据（列缺失按空串补齐，多余列忽略）。 */
    public static void writeRow(Writer writer, List<Object> values) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(escape(values.get(i)));
        }
        sb.append("\r\n");
        writer.write(sb.toString());
        writer.flush();
    }

    /**
     * 写一行 Map 数据（按给定列顺序取值；键名大小写不敏感）。
     *
     * <p>大小写不敏感的理由：JDBC 驱动的 Map 结果键名沿用数据库返回的列名大小写
     * （MySQL 原样 / H2 可能大写）。若按精确键取值，同一份代码跨库行为不同且静默取空。
     */
    public static void writeMapRow(Writer writer, Map<String, Object> row, List<String> columns)
            throws IOException {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < columns.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(escape(cell(row, columns.get(i))));
        }
        sb.append("\r\n");
        writer.write(sb.toString());
        writer.flush();
    }

    /** Map 取值（键名大小写不敏感）。 */
    static Object cell(Map<String, Object> row, String key) {
        if (row == null) {
            return null;
        }
        Object direct = row.get(key);
        if (direct != null) {
            return direct;
        }
        for (Map.Entry<String, Object> e : row.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(key)) {
                return e.getValue();
            }
        }
        return null;
    }

    /** 字段转义：null → 空串；含逗号/引号/换行则整体加引号且内部引号翻倍。 */
    static String escape(Object value) {
        if (value == null) {
            return "";
        }
        String s = String.valueOf(value);
        if (s.indexOf(',') >= 0 || s.indexOf('"') >= 0 || s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0) {
            return '"' + s.replace("\"", "\"\"") + '"';
        }
        return s;
    }
}
