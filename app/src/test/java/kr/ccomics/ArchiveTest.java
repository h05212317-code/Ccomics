package kr.ccomics;

import static org.junit.Assert.*;

import java.io.*;
import java.util.*;
import org.apache.commons.compress.archivers.zip.*;
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel;
import org.junit.Test;

public class ArchiveTest {
  @Test
  public void zipAndZip64WithComments() throws Exception {
    for (Zip64Mode mode : new Zip64Mode[] {Zip64Mode.Never, Zip64Mode.Always}) {
      ByteArrayOutputStream sink = new ByteArrayOutputStream();
      try (ZipArchiveOutputStream zip = new ZipArchiveOutputStream(sink)) {
        zip.setUseZip64(mode);
        zip.setComment("comic archive");
        zip.putArchiveEntry(new ZipArchiveEntry("pages/1.jpg"));
        zip.write(new byte[] {1, 2, 3});
        zip.closeArchiveEntry();
      }
      try (SeekableInMemoryByteChannel ch = new SeekableInMemoryByteChannel(sink.toByteArray())) {
        Archive.validateDirectory(ch);
        assertEquals(0, ch.position());
      }
    }
  }

  @Test(expected = IOException.class)
  public void rejectsTruncatedZip() throws Exception {
    Archive.validateDirectory(new SeekableInMemoryByteChannel(new byte[] {80, 75, 3, 4, 0}));
  }

  @Test
  public void opensUtf8WithoutFlagMs949AndMixedEncodingZips() throws Exception {
    // 1) UTF-8 플래그(bit 11) 없이 UTF-8 한글 파일명을 담은 ZIP (예: 원피스 116권.zip)
    byte[] utf8NoFlag = buildZipWithEncoding("UTF-8", false, "원피스(ONE PIECE) 1180화-0.jpg", "원피스 1184화-1.gif");
    try (SeekableInMemoryByteChannel ch = new SeekableInMemoryByteChannel(utf8NoFlag);
        ZipFile zf = Archive.zipFile(ch)) {
      assertNotNull(zf.getEntry("원피스(ONE PIECE) 1180화-0.jpg"));
      assertNotNull(zf.getEntry("원피스 1184화-1.gif"));
      assertTrue(Order.image("원피스 1184화-1.gif"));
    }

    // 2) 전통 MS949(CP949) 한글 파일명을 담은 ZIP
    byte[] ms949Zip = buildZipWithEncoding("MS949", false, "나루토 1권-001.jpg", "나루토 1권-002.png");
    try (SeekableInMemoryByteChannel ch = new SeekableInMemoryByteChannel(ms949Zip);
        ZipFile zf = Archive.zipFile(ch)) {
      assertNotNull(zf.getEntry("나루토 1권-001.jpg"));
      assertNotNull(zf.getEntry("나루토 1권-002.png"));
    }

    // 3) 같은 ZIP 안에 MS949 항목과 UTF-8(플래그 없음) 항목이 뒤섞인 경우에도 ISO-8859-1 폴백으로 열려야 한다.
    byte[] mixed = buildMixedEncodingZip();
    try (SeekableInMemoryByteChannel ch = new SeekableInMemoryByteChannel(mixed);
        ZipFile zf = Archive.zipFile(ch)) {
      int imgCount = 0;
      Enumeration<ZipArchiveEntry> all = zf.getEntries();
      while (all.hasMoreElements()) {
        if (Order.image(all.nextElement().getName())) imgCount++;
      }
      assertEquals(2, imgCount);
    }
  }

  private static byte[] buildZipWithEncoding(String charset, boolean useUtf8Flag, String... names)
      throws Exception {
    ByteArrayOutputStream sink = new ByteArrayOutputStream();
    try (ZipArchiveOutputStream zos = new ZipArchiveOutputStream(sink)) {
      zos.setEncoding(charset);
      zos.setUseLanguageEncodingFlag(useUtf8Flag);
      for (String n : names) {
        zos.putArchiveEntry(new ZipArchiveEntry(n));
        zos.write(new byte[] {1, 2, 3});
        zos.closeArchiveEntry();
      }
    }
    return sink.toByteArray();
  }

  /** MS949 엔트리 + UTF-8(bit11=0) 엔트리가 공존하는 ZIP 생성. */
  private static byte[] buildMixedEncodingZip() throws Exception {
    ByteArrayOutputStream sink = new ByteArrayOutputStream();
    try (ZipArchiveOutputStream zos = new ZipArchiveOutputStream(sink)) {
      zos.setEncoding("ISO-8859-1");
      zos.setUseLanguageEncodingFlag(false);
      String rawMs949 = new String("가나다_01.jpg".getBytes("MS949"), "ISO-8859-1");
      String rawUtf8 = new String("원피스_02.jpg".getBytes("UTF-8"), "ISO-8859-1");
      zos.putArchiveEntry(new ZipArchiveEntry(rawMs949));
      zos.write(new byte[] {1, 2, 3});
      zos.closeArchiveEntry();
      zos.putArchiveEntry(new ZipArchiveEntry(rawUtf8));
      zos.write(new byte[] {4, 5, 6});
      zos.closeArchiveEntry();
    }
    return sink.toByteArray();
  }

  @Test
  public void widePagesStayAloneAndEveryPageAppearsOnce() {
    BitSet wide = new BitSet();
    wide.set(2);
    wide.set(6);
    wide.set(7);
    for (int n = 1; n < 25; n++)
      for (boolean solo : new boolean[] {true, false}) {
        int start = 0;
        while (start < n) {
          int[] group = Order.spreadWithWidePages(start, n, true, solo, wide);
          for (int p : group) {
            assertEquals(start++, p);
            if (wide.get(p)) assertEquals(1, group.length);
            assertArrayEquals(group, Order.spreadWithWidePages(p, n, true, solo, wide));
          }
        }
        assertEquals(n, start);
      }
  }
}
