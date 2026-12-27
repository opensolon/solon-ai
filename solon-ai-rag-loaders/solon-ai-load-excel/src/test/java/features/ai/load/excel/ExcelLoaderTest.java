package features.ai.load.excel;

import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.noear.snack4.ONode;
import org.junit.jupiter.api.Test;
import org.noear.solon.ai.rag.Document;
import org.noear.solon.ai.rag.loader.ExcelLoader;
import org.noear.solon.core.util.ResourceUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class ExcelLoaderTest {
    private static final Logger log = LoggerFactory.getLogger(ExcelLoaderTest.class);

    @Test
    public void test1() throws Exception {
        ExcelLoader loader = new ExcelLoader(ResourceUtil.getResource("demo.xlsx"));
        List<Document> docs = loader.load();
        System.out.println(docs);
    }

    @Test
    public void test2() throws Exception {
        ExcelLoader loader = new ExcelLoader(ResourceUtil.getResource("demo.xls"));
        List<Document> docs = loader.load();
        System.out.println(docs);
    }

    private static List<Map<String, Object>> load(Object[]... rows) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Workbook workbook = new XSSFWorkbook()) {
            Sheet sheet = workbook.createSheet();
            for (int r = 0; r < rows.length; r++) {
                Row row = sheet.createRow(r);
                for (int c = 0; c < rows[r].length; c++) {
                    if (rows[r][c] != null) {
                        row.createCell(c).setCellValue(String.valueOf(rows[r][c]));
                    }
                }
            }
            workbook.write(out);
        }

        List<Document> docs = new ExcelLoader(() -> new ByteArrayInputStream(out.toByteArray())).load();
        assertEquals(1, docs.size());
        return ONode.deserialize(docs.get(0).getContent(), List.class);
    }

    @Test
    public void emptyCellKeepsColumns() throws Exception {
        List<Map<String, Object>> rows = load(
                new Object[]{"name", "phone", "city"},
                new Object[]{"Li", null, "Beijing"},
                new Object[]{null, "123", "Shanghai"});

        assertEquals("Li", rows.get(0).get("name"));
        assertEquals("Beijing", rows.get(0).get("city"));
        assertEquals("null", rows.get(0).get("phone"));
        assertEquals("123", rows.get(1).get("phone"));
        assertEquals("Shanghai", rows.get(1).get("city"));
    }

    @Test
    public void tableNotInFirstColumn() throws Exception {
        List<Map<String, Object>> rows = load(
                new Object[]{null, "name", "city"},
                new Object[]{null, "Li", "Beijing"});

        assertEquals(new HashSet<>(Arrays.asList("name", "city")), rows.get(0).keySet());
        assertEquals("Beijing", rows.get(0).get("city"));
    }

    @Test
    public void emptyRowDoesNotEndTheSheet() throws Exception {
        List<Map<String, Object>> rows = load(
                new Object[]{"name"},
                new Object[]{"Li"},
                new Object[]{""},
                new Object[]{},
                new Object[]{"Wang"});

        assertEquals("Wang", rows.get(rows.size() - 1).get("name"));
    }
}
