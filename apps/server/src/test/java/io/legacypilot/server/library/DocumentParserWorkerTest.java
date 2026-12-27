package io.legacypilot.server.library;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.encryption.AccessPermission;
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DocumentParserWorkerTest {
  @TempDir Path temporary;

  @Test
  void extractsOrderedUnicodeWordParagraphsAndTableRowsWithWarnings() throws Exception {
    var file = temporary.resolve("rules.docx");
    try (var document = new XWPFDocument()) {
      document.createParagraph().createRun().setText("转账需求：每日限额十万元。");
      var table = document.createTable(2, 2);
      table.getRow(0).getCell(0).setText("字段");
      table.getRow(0).getCell(1).setText("类型");
      table.getRow(1).getCell(0).setText("amount_cents");
      table.getRow(1).getCell(1).setText("BIGINT 整数分");
      document.createParagraph().createRun().setText("表格后的接口 POST /api/transfers");
      try (var out = Files.newOutputStream(file)) {
        document.write(out);
      }
    }
    var value = DocumentParserWorker.extract(file, "rules.docx");
    Files.createDirectories(Path.of("target/library-format-fixtures"));
    Files.copy(
        file,
        Path.of("target/library-format-fixtures/rules.docx"),
        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    assertTrue(value.text().contains("# Word 段落 1\n转账需求"));
    assertTrue(value.text().contains("表格 1 行 1 | 字段 | 类型"));
    assertTrue(value.text().contains("表格 1 行 2 | amount_cents | BIGINT 整数分"));
    assertTrue(value.text().indexOf("Word 表格 1") < value.text().indexOf("Word 段落 2"));
    assertFalse(value.warnings().isEmpty());
    assertFalse(value.text().contains("第 1 页"));
  }

  @Test
  void retainsRealPdfPageNumbersAndRejectsMixedScannedOrBlankPages() throws Exception {
    var file = pdf("rules.pdf", List.of("Daily limit: 100000 CNY", "Refund window: 7 days"));
    var value = DocumentParserWorker.extract(file, "rules.pdf");
    Files.createDirectories(Path.of("target/library-format-fixtures"));
    Files.copy(
        file,
        Path.of("target/library-format-fixtures/rules.pdf"),
        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    assertTrue(value.text().contains("# PDF 第 1 页\nDaily limit: 100000 CNY"));
    assertTrue(value.text().contains("# PDF 第 2 页\nRefund window: 7 days"));
    assertTrue(value.warnings().stream().anyMatch(w -> w.contains("OCR")));
    var mixed = pdf("mixed.pdf", List.of("Page one", ""));
    Files.copy(
        mixed,
        Path.of("target/library-format-fixtures/mixed.pdf"),
        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    assertEquals(
        "PDF_NO_TEXT_PAGES:2",
        assertThrows(
                IllegalArgumentException.class,
                () -> DocumentParserWorker.extract(mixed, "mixed.pdf"))
            .getMessage());
    var scan = pdf("scan.pdf", List.of(""));
    assertEquals(
        "PDF_NO_TEXT_PAGES:1",
        assertThrows(
                IllegalArgumentException.class,
                () -> DocumentParserWorker.extract(scan, "scan.pdf"))
            .getMessage());
    var scanned = temporary.resolve("scanned-image.pdf");
    try (var document = org.apache.pdfbox.Loader.loadPDF(scan.toFile())) {
      var image =
          new java.awt.image.BufferedImage(400, 200, java.awt.image.BufferedImage.TYPE_INT_RGB);
      var graphics = image.createGraphics();
      try {
        graphics.setColor(java.awt.Color.WHITE);
        graphics.fillRect(0, 0, 400, 200);
        graphics.setColor(java.awt.Color.BLACK);
        graphics.drawString("Scanned daily limit: 100000 CNY", 20, 80);
      } finally {
        graphics.dispose();
      }
      var raster =
          org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory.createFromImage(document, image);
      try (var content = new PDPageContentStream(document, document.getPage(0))) {
        content.drawImage(raster, 50, 500);
      }
      document.save(scanned.toFile());
    }
    assertEquals(
        "PDF_NO_TEXT_PAGES:1",
        assertThrows(
                IllegalArgumentException.class,
                () -> DocumentParserWorker.extract(scanned, "scanned-image.pdf"))
            .getMessage());
    Files.copy(
        scanned,
        Path.of("target/library-format-fixtures/scanned-image.pdf"),
        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
  }

  @Test
  void rejectsEncryptedAndOverPageLimitPdfAndCorruptOrMislabeledFormats() throws Exception {
    var encrypted = temporary.resolve("locked.pdf");
    try (var document = new PDDocument()) {
      document.addPage(new PDPage());
      document.protect(new StandardProtectionPolicy("owner", "password", new AccessPermission()));
      document.save(encrypted.toFile());
    }
    assertEquals(
        "PDF_ENCRYPTED",
        assertThrows(
                IllegalArgumentException.class,
                () -> DocumentParserWorker.extract(encrypted, "locked.pdf"))
            .getMessage());
    var tooMany = temporary.resolve("pages.pdf");
    try (var document = new PDDocument()) {
      for (int i = 0; i < 301; i++) {
        document.addPage(new PDPage());
      }
      document.save(tooMany.toFile());
    }
    assertEquals(
        "PDF_PAGE_LIMIT",
        assertThrows(
                IllegalArgumentException.class,
                () -> DocumentParserWorker.extract(tooMany, "pages.pdf"))
            .getMessage());
    var fake = Files.writeString(temporary.resolve("fake"), "not a document");
    assertThrows(Exception.class, () -> DocumentParserWorker.extract(fake, "fake.pdf"));
    assertThrows(Exception.class, () -> DocumentParserWorker.extract(fake, "fake.docx"));
    assertThrows(
        IllegalArgumentException.class, () -> DocumentParserWorker.extract(fake, "legacy.doc"));
  }

  @Test
  void preservesUtf8BomAndLineNormalizationAndRejectsInvalidOrUnboundedText() throws Exception {
    var text = Files.writeString(temporary.resolve("text"), "\ufeff# 需求\r\n转账\r规则");
    assertEquals("# 需求\n转账\n规则", DocumentParserWorker.extract(text, "readme.md").text());
    assertTrue(DocumentParserWorker.extract(text, "readme.txt").warnings().isEmpty());
    Files.write(text, new byte[] {(byte) 0xc3, 0x28});
    assertEquals(
        "INVALID_UTF8",
        assertThrows(
                IllegalArgumentException.class,
                () -> DocumentParserWorker.extract(text, "text.txt"))
            .getMessage());
    for (var invalid : List.of("", " \n", "a\u0000b", "x".repeat(500001))) {
      Files.writeString(text, invalid);
      assertThrows(
          IllegalArgumentException.class, () -> DocumentParserWorker.extract(text, "text.md"));
    }
    Files.write(text, new byte[10 * 1024 * 1024 + 1]);
    assertEquals(
        "FILE_LIMIT",
        assertThrows(
                IllegalArgumentException.class,
                () -> DocumentParserWorker.extract(text, "text.txt"))
            .getMessage());
  }

  @Test
  void rejectsWordZipBombsActiveObjectsTraversalXmlEntitiesAndTrackedStructures() throws Exception {
    var normal =
        "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body/></w:document>";
    for (var entry :
        List.of(
            "../escape",
            "/absolute",
            "a/b/c/d/e/f/g/h/i/j/k",
            "word/vbaProject.bin",
            "word/embeddings/object.docx")) {
      var file =
          zip(
              "entry.docx",
              List.of(new Part("word/document.xml", normal), new Part(entry, "blocked")));
      assertThrows(
          IllegalArgumentException.class,
          () -> DocumentParserWorker.extract(file, "entry.docx"),
          entry);
    }
    var huge =
        zip("huge.docx", List.of(new Part("word/document.xml", "x".repeat(16 * 1024 * 1024 + 1))));
    assertEquals(
        "DOCX_ARCHIVE_LIMIT",
        assertThrows(
                IllegalArgumentException.class,
                () -> DocumentParserWorker.extract(huge, "huge.docx"))
            .getMessage());
    var entries = new java.util.ArrayList<Part>();
    for (int i = 0; i < 1001; i++) {
      entries.add(new Part("p" + i, "x"));
    }
    var count = zip("count.docx", entries);
    assertEquals(
        "DOCX_ARCHIVE_LIMIT",
        assertThrows(
                IllegalArgumentException.class,
                () -> DocumentParserWorker.extract(count, "count.docx"))
            .getMessage());
    for (var xml :
        List.of(
            "<!DOCTYPE document [<!ENTITY xxe SYSTEM 'file:///etc/passwd'>]><document>&xxe;</document>",
            "<w:document xmlns:w='http://schemas.openxmlformats.org/wordprocessingml/2006/main'><w:ins/></w:document>",
            "<w:document xmlns:w='http://schemas.openxmlformats.org/wordprocessingml/2006/main'><w:txbxContent/></w:document>")) {
      var file = zip("xml.docx", List.of(new Part("word/document.xml", xml)));
      assertThrows(Exception.class, () -> DocumentParserWorker.extract(file, "xml.docx"));
    }
    var macro =
        zip(
            "macro.docx",
            List.of(
                new Part("word/document.xml", normal),
                new Part(
                    "[Content_Types].xml",
                    "<Types><Override ContentType='application/vnd.ms-word.document."
                        + "macroEnabled.main+xml'/></Types>")));
    assertEquals(
        "DOCX_ACTIVE_CONTENT",
        assertThrows(
                IllegalArgumentException.class,
                () -> DocumentParserWorker.extract(macro, "macro.docx"))
            .getMessage());
  }

  @Test
  void writesBoundedWorkerProtocolAndFailureCodeWithoutSourceContents() throws Exception {
    var input = Files.writeString(temporary.resolve("input"), "规则：十万元。");
    var output = temporary.resolve("output");
    var warnings = temporary.resolve("warnings");
    var error = temporary.resolve("error");
    var args =
        new String[] {
          input.toString(), output.toString(), warnings.toString(), "rules.txt", error.toString()
        };
    DocumentParserWorker.main(args);
    assertEquals("规则：十万元。", Files.readString(output));
    assertEquals("", Files.readString(warnings));
    Files.write(input, new byte[] {(byte) 0xc3, 0x28});
    assertThrows(IllegalStateException.class, () -> DocumentParserWorker.main(args));
    assertEquals("INVALID_UTF8", Files.readString(error));
  }

  @Test
  void executesActualBoundedJvmWithReadonlyInputAndCleansRuntime() throws Exception {
    var storage = Files.createDirectory(temporary.resolve("runtime")).toRealPath();
    var input = Files.writeString(temporary.resolve("original.txt"), "# 转账规则\n转账需要权限。");
    var sandboxExecutable = "/usr/bin/sandbox-exec";
    try (var sandbox = new DocumentParserSandbox(storage)) {
      var parsed = sandbox.parse(input, "rules.txt", sandboxExecutable);
      assertTrue(parsed.text().contains("转账需要权限"));
      assertEquals("# 转账规则\n转账需要权限。", Files.readString(input));
      var file = pdf("child.pdf", List.of("Payment limit 100000"));
      if (System.getProperty("os.name").startsWith("Mac")
          && Files.isExecutable(Path.of(sandboxExecutable))) {
        assertTrue(
            sandbox.parse(file, "child.pdf", sandboxExecutable).text().contains("PDF 第 1 页"));
        var word = Files.write(temporary.resolve("child.docx"), wordBytes("每日限额为十万元。"));
        assertTrue(
            sandbox.parse(word, "child.docx", sandboxExecutable).text().contains("Word 段落 1"));
      } else {
        assertThrows(
            IllegalStateException.class, () -> sandbox.parse(file, "child.pdf", sandboxExecutable));
      }
      assertThrows(
          IllegalStateException.class,
          () -> sandbox.parse(file, "child.pdf", storage.resolve("missing").toString()));
      Files.write(input, new byte[] {(byte) 0xc3, 0x28});
      assertTrue(
          assertThrows(
                  IllegalArgumentException.class,
                  () -> sandbox.parse(input, "rules.txt", sandboxExecutable))
              .getMessage()
              .contains("UTF-8"));
    }
    try (var paths = Files.list(storage)) {
      assertEquals(0, paths.count());
    }
  }

  public static byte[] wordBytes(String text) throws Exception {
    try (var document = new XWPFDocument();
        var output = new ByteArrayOutputStream()) {
      document.createParagraph().createRun().setText(text);
      document.write(output);
      return output.toByteArray();
    }
  }

  @Test
  void killsTimedOutChildBeforeDeletingItsTemporaryInputAndRejectsUnboundedTimeout()
      throws Exception {
    var storage = Files.createDirectory(temporary.resolve("timeout-runtime")).toRealPath();
    var input = Files.writeString(temporary.resolve("timeout.txt"), "bounded input");
    assertThrows(
        IllegalArgumentException.class,
        () -> new DocumentParserSandbox(storage, java.time.Duration.ZERO));
    assertThrows(
        IllegalArgumentException.class,
        () -> new DocumentParserSandbox(storage, java.time.Duration.ofSeconds(31)));
    try (var sandbox = new DocumentParserSandbox(storage, java.time.Duration.ofMillis(1))) {
      assertTrue(
          assertThrows(
                  IllegalArgumentException.class,
                  () -> sandbox.parse(input, "timeout.txt", "/usr/bin/sandbox-exec"))
              .getMessage()
              .contains("超时"));
      assertTrue(
          ProcessHandle.current()
              .descendants()
              .noneMatch(
                  process ->
                      process
                          .info()
                          .commandLine()
                          .orElse("")
                          .contains(DocumentParserWorker.class.getName())));
      try (var paths = Files.list(storage)) {
        assertTrue(paths.noneMatch(path -> path.getFileName().toString().startsWith("parse-")));
      }
    }
    try (var paths = Files.list(storage)) {
      assertEquals(0, paths.count());
    }
  }

  private Path pdf(String name, List<String> pages) throws Exception {
    var file = temporary.resolve(name);
    try (var document = new PDDocument()) {
      for (var text : pages) {
        var page = new PDPage();
        document.addPage(page);
        if (!text.isEmpty()) {
          try (var content = new PDPageContentStream(document, page)) {
            content.beginText();
            content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
            content.newLineAtOffset(50, 700);
            content.showText(text);
            content.endText();
          }
        }
      }
      document.save(file.toFile());
    }
    return file;
  }

  private record Part(String name, String content) {}

  private Path zip(String name, List<Part> parts) throws Exception {
    var path = temporary.resolve(name);
    try (var output = new ZipOutputStream(Files.newOutputStream(path))) {
      for (var part : parts) {
        output.putNextEntry(new ZipEntry(part.name()));
        output.write(part.content().getBytes(StandardCharsets.UTF_8));
        output.closeEntry();
      }
    }
    return path;
  }
}
