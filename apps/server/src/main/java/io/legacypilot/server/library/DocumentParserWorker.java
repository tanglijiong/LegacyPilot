package io.legacypilot.server.library;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipInputStream;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.openxml4j.opc.PackageAccess;
import org.apache.poi.openxml4j.util.ZipSecureFile;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;

/** Entry point for the isolated parser JVM. Never invoked on a request/worker thread. */
public final class DocumentParserWorker {
  private static final int MAX_TEXT = 500_000;
  private static final long MAX_FILE = 10L * 1024 * 1024;

  private DocumentParserWorker() {}

  public record Extraction(String text, List<String> warnings) {
    public Extraction {
      warnings = List.copyOf(warnings);
    }
  }

  public static void main(String[] args) throws IOException {
    try {
      var result = extract(Path.of(args[0]), args[3]);
      Files.writeString(Path.of(args[1]), result.text(), StandardCharsets.UTF_8);
      Files.writeString(
          Path.of(args[2]), String.join("\n", result.warnings()), StandardCharsets.UTF_8);
    } catch (Exception | OutOfMemoryError | StackOverflowError failure) {
      var message = failure.getMessage();
      var code =
          message != null && message.matches("[A-Z0-9_]+(?::[0-9,]+)?")
              ? message
              : "INVALID_DOCUMENT";
      if (failure instanceof OutOfMemoryError || failure instanceof StackOverflowError) {
        code = "RESOURCE_LIMIT";
      }
      Files.writeString(Path.of(args[4]), code, StandardCharsets.UTF_8);
      throw new IllegalStateException(code);
    }
  }

  public static Extraction extract(Path input, String filename)
      throws IOException,
          org.apache.poi.openxml4j.exceptions.InvalidFormatException,
          XMLStreamException {
    if (Files.size(input) > MAX_FILE) {
      throw new IllegalArgumentException("FILE_LIMIT");
    }
    var lower = filename.toLowerCase(Locale.ROOT);
    Extraction result;
    if (lower.endsWith(".docx")) {
      result = docx(input);
    } else if (lower.endsWith(".pdf")) {
      result = pdf(input);
    } else if (lower.endsWith(".md") || lower.endsWith(".txt")) {
      result = utf8(input);
    } else {
      throw new IllegalArgumentException("UNSUPPORTED_FORMAT");
    }
    var text = result.text().replace("\r\n", "\n").replace('\r', '\n');
    if (text.length() > MAX_TEXT) {
      throw new IllegalArgumentException("TEXT_LIMIT");
    }
    if (text.isBlank() || text.indexOf('\u0000') >= 0) {
      throw new IllegalArgumentException("EMPTY_TEXT");
    }
    return new Extraction(text, result.warnings());
  }

  private static Extraction utf8(Path input) throws IOException {
    String text;
    try {
      text =
          StandardCharsets.UTF_8
              .newDecoder()
              .onMalformedInput(CodingErrorAction.REPORT)
              .onUnmappableCharacter(CodingErrorAction.REPORT)
              .decode(ByteBuffer.wrap(Files.readAllBytes(input)))
              .toString();
    } catch (java.nio.charset.CharacterCodingException failure) {
      throw new IllegalArgumentException("INVALID_UTF8", failure);
    }
    return new Extraction(text.startsWith("\ufeff") ? text.substring(1) : text, List.of());
  }

  private static Extraction pdf(Path input) throws IOException {
    var text = new LimitedWriter();
    var emptyPages = new ArrayList<String>();
    try (text;
        var document = Loader.loadPDF(input.toFile())) {
      if (document.isEncrypted() || !document.getCurrentAccessPermission().canExtractContent()) {
        throw new IllegalArgumentException("PDF_ENCRYPTED");
      }
      int pages = document.getNumberOfPages();
      if (pages > 300) {
        throw new IllegalArgumentException("PDF_PAGE_LIMIT");
      }
      var stripper = new PDFTextStripper();
      stripper.setSortByPosition(true);
      for (int page = 1; page <= pages; page++) {
        var pageText = new LimitedWriter();
        try (pageText) {
          stripper.setStartPage(page);
          stripper.setEndPage(page);
          stripper.writeText(document, pageText);
          if (pageText.value().isBlank()) {
            emptyPages.add(Integer.toString(page));
          }
          text.append("# PDF 第 " + page + " 页\n").append(pageText.value()).append("\n");
        }
      }
    } catch (InvalidPasswordException failure) {
      throw new IllegalArgumentException("PDF_ENCRYPTED", failure);
    }
    if (!emptyPages.isEmpty()) {
      throw new IllegalArgumentException("PDF_NO_TEXT_PAGES:" + String.join(",", emptyPages));
    }
    return new Extraction(
        text.value(),
        List.of(
            "PDF 按页抽取并标注真实页号；双栏、表格的阅读顺序可能变化，请对照原件核对关键字段。",
            "未执行 OCR、脚本或附件。含少量文字的扫描页仍可能缺少图像内容；可抽取文字不代表页面完整。"));
  }

  private static Extraction docx(Path input)
      throws IOException,
          org.apache.poi.openxml4j.exceptions.InvalidFormatException,
          XMLStreamException {
    boolean external = preflightDocx(input);
    ZipSecureFile.setMaxEntrySize(16L * 1024 * 1024);
    ZipSecureFile.setMinInflateRatio(0.01);
    ZipSecureFile.setMaxTextSize(MAX_TEXT);
    var text = new LimitedWriter();
    int paragraphs = 0;
    int tables = 0;
    try (text;
        var container = OPCPackage.open(input.toFile(), PackageAccess.READ);
        var document = new XWPFDocument(container)) {
      for (var element : document.getBodyElements()) {
        if (element instanceof XWPFParagraph paragraph) {
          paragraphs++;
          var value = paragraph.getText();
          if (!value.isBlank()) {
            text.append("# Word 段落 " + paragraphs + "\n").append(value).append("\n\n");
          }
        } else if (element instanceof XWPFTable table) {
          tables++;
          text.append("# Word 表格 " + tables + "\n");
          for (int row = 0; row < table.getNumberOfRows(); row++) {
            var cells = new ArrayList<String>();
            for (var cell : table.getRow(row).getTableCells()) {
              if (!cell.getTables().isEmpty()) {
                throw new IllegalArgumentException("DOCX_NESTED_TABLE");
              }
              cells.add(cell.getText().replace("\n", " / ").replace("|", "\\|"));
            }
            text.append(
                "表格 " + tables + " 行 " + (row + 1) + " | " + String.join(" | ", cells) + "\n");
          }
          text.append("\n");
        }
      }
    }
    if (paragraphs == 0 && tables == 0) {
      throw new IllegalArgumentException("EMPTY_TEXT");
    }
    var warnings =
        new ArrayList<>(
            List.of(
                "Word 按正文段落及表格顺序抽取，表格首行一并保留；不生成 Word 页码。",
                "页眉页脚、批注、图片和嵌入对象未纳入正文，请核对原件；未执行宏或外部链接。"));
    if (external) {
      warnings.add("检测到外部关系：仅保留可读取的正文显示文字，未跟随或访问外部目标。");
    }
    return new Extraction(text.value(), warnings);
  }

  private static boolean preflightDocx(Path input) throws IOException, XMLStreamException {
    long total = 0;
    int entries = 0;
    boolean body = false;
    boolean external = false;
    Set<String> names = new HashSet<>();
    var factory = XMLInputFactory.newFactory();
    factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
    factory.setProperty("javax.xml.stream.isSupportingExternalEntities", false);
    factory.setXMLResolver(
        (publicId, systemId, base, namespace) -> {
          throw new XMLStreamException("DOCX_EXTERNAL_XML");
        });
    try (var zip = new ZipInputStream(Files.newInputStream(input))) {
      for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
        var name = entry.getName();
        if (++entries > 1000
            || !names.add(name)
            || name.startsWith("/")
            || name.contains("\\")
            || name.contains("../")
            || name.split("/").length > 10) {
          throw new IllegalArgumentException("DOCX_ARCHIVE_LIMIT");
        }
        var bytes = zip.readNBytes(16 * 1024 * 1024 + 1);
        total += bytes.length;
        if (bytes.length > 16 * 1024 * 1024 || total > 32L * 1024 * 1024) {
          throw new IllegalArgumentException("DOCX_ARCHIVE_LIMIT");
        }
        var lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".bin") || lower.startsWith("word/embeddings/")) {
          throw new IllegalArgumentException("DOCX_ACTIVE_CONTENT");
        }
        if (name.equals("word/document.xml")) {
          body = true;
        }
        if (lower.endsWith(".xml") || lower.endsWith(".rels")) {
          var reader = factory.createXMLStreamReader(new ByteArrayInputStream(bytes));
          try {
            while (reader.hasNext()) {
              int event = reader.next();
              if (event == XMLStreamConstants.DTD || event == XMLStreamConstants.ENTITY_REFERENCE) {
                throw new IllegalArgumentException("DOCX_EXTERNAL_XML");
              }
              if (event == XMLStreamConstants.START_ELEMENT) {
                var local = reader.getLocalName();
                if (name.equals("word/document.xml")
                    && Set.of("ins", "del", "txbxContent", "altChunk").contains(local)) {
                  throw new IllegalArgumentException("DOCX_UNSUPPORTED_STRUCTURE");
                }
                for (int i = 0; i < reader.getAttributeCount(); i++) {
                  var value = reader.getAttributeValue(i);
                  external |=
                      reader.getAttributeLocalName(i).equals("TargetMode")
                          && value.equalsIgnoreCase("External");
                  if (name.equals("[Content_Types].xml")
                      && value.toLowerCase(Locale.ROOT).contains("macroenabled")) {
                    throw new IllegalArgumentException("DOCX_ACTIVE_CONTENT");
                  }
                }
              }
            }
          } finally {
            reader.close();
          }
        }
      }
    }
    if (!body) {
      throw new IllegalArgumentException("INVALID_DOCX");
    }
    return external;
  }

  private static final class LimitedWriter extends Writer {
    private final StringBuilder text = new StringBuilder();

    @Override
    public void write(char[] chars, int offset, int count) throws IOException {
      if (text.length() + count > MAX_TEXT) {
        throw new IOException("TEXT_LIMIT");
      }
      text.append(chars, offset, count);
    }

    String value() {
      return text.toString();
    }

    @Override
    public void flush() {}

    @Override
    public void close() {}
  }
}
