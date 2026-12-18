package com.anjunar.jcommander.document

import java.io.{ByteArrayInputStream, ByteArrayOutputStream}
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.zip.{ZipEntry, ZipInputStream, ZipOutputStream}

/** Small Word files made by hand: text, a table and a picture, and on demand an `altChunk`, which cannot be kept. */
object WordSamples:
  private val png = Base64.getDecoder.decode(
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg=="
  )

  def word(text: String, lossy: Boolean = false): Array[Byte] =
    val office = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    val picture =
      """<w:r><w:drawing><wp:inline xmlns:wp="http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing"><wp:extent cx="952500" cy="952500"/><wp:docPr id="1" name="Bild"/><a:graphic xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"><a:graphicData uri="http://schemas.openxmlformats.org/drawingml/2006/picture"><pic:pic xmlns:pic="http://schemas.openxmlformats.org/drawingml/2006/picture"><pic:nvPicPr><pic:cNvPr id="1" name="Bild"/><pic:cNvPicPr/></pic:nvPicPr><pic:blipFill><a:blip r:embed="rId1"/><a:stretch><a:fillRect/></a:stretch></pic:blipFill><pic:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="952500" cy="952500"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom></pic:spPr></pic:pic></a:graphicData></a:graphic></wp:inline></w:drawing></w:r>"""
    val chunk = if lossy then """<w:altChunk r:id="rId2"/>""" else ""
    val body =
      s"""<w:p><w:r><w:rPr><w:b/></w:rPr><w:t>$text</w:t></w:r></w:p><w:tbl><w:tblPr><w:tblW w:w="0" w:type="auto"/></w:tblPr><w:tblGrid><w:gridCol w:w="4000"/></w:tblGrid><w:tr><w:tc><w:tcPr><w:tcW w:w="4000" w:type="dxa"/></w:tcPr><w:p><w:r><w:t>Zelle</w:t></w:r></w:p></w:tc></w:tr></w:tbl>$chunk<w:p>$picture</w:p><w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1417" w:right="1417" w:bottom="1134" w:left="1417" w:header="708" w:footer="708" w:gutter="0"/></w:sectPr>"""
    zip(
      "[Content_Types].xml" -> xml(
        """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Default Extension="png" ContentType="image/png"/><Default Extension="html" ContentType="text/html"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>"""
      ),
      "_rels/.rels" -> xml(
        s"""<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="$office/officeDocument" Target="word/document.xml"/></Relationships>"""
      ),
      "word/document.xml" -> xml(
        s"""<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" xmlns:r="$office"><w:body>$body</w:body></w:document>"""
      ),
      "word/_rels/document.xml.rels" -> xml(
        s"""<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="$office/image" Target="media/image1.png"/>${
            if lossy then s"""<Relationship Id="rId2" Type="$office/aFChunk" Target="chunk.html"/>""" else ""
          }</Relationships>"""
      ),
      "word/media/image1.png" -> png,
      "word/chunk.html"       -> "<p>Fremd</p>".getBytes(StandardCharsets.UTF_8)
    )

  def entries(bytes: Array[Byte]): Map[String, Array[Byte]] =
    val in = new ZipInputStream(new ByteArrayInputStream(bytes))
    Iterator.continually(in.getNextEntry).takeWhile(_ != null).map(entry => entry.getName -> in.readAllBytes()).toMap

  def documentXml(bytes: Array[Byte]): String = new String(entries(bytes)("word/document.xml"), StandardCharsets.UTF_8)

  private def xml(text: String): Array[Byte] =
    ("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""" + text).getBytes(StandardCharsets.UTF_8)

  private def zip(files: (String, Array[Byte])*): Array[Byte] =
    val out = new ByteArrayOutputStream()
    val zip = new ZipOutputStream(out)
    files.foreach { (name, bytes) => zip.putNextEntry(new ZipEntry(name)); zip.write(bytes); zip.closeEntry() }
    zip.close()
    out.toByteArray
