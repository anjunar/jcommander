package com.anjunar.jcommander.vfs.s3

import java.io.ByteArrayInputStream
import javax.xml.stream.XMLStreamConstants
import scala.util.Try

import com.anjunar.jcommander.vfs.http.HttpSupport

/** A small element tree of an S3 answer (lists of at most 1000 entries, errors), by local names. */
private[s3] final case class S3Xml(name: String, text: String, children: Vector[S3Xml]):
  def all(child: String): Vector[S3Xml] = children.filter(_.name == child)
  def first(child: String): Option[S3Xml] = children.find(_.name == child)
  def textOf(child: String): Option[String] = first(child).map(_.text)

private[s3] object S3Xml:
  def parse(bytes: Array[Byte]): Option[S3Xml] =
    if bytes.isEmpty then None
    else
      Try {
        val reader = HttpSupport.xml(new ByteArrayInputStream(bytes))
        try
          var stack  = List.empty[(String, StringBuilder, Vector[S3Xml])]
          var result = Option.empty[S3Xml]
          while reader.hasNext && result.isEmpty do
            reader.next() match
              case XMLStreamConstants.START_ELEMENT =>
                stack = (reader.getLocalName, new StringBuilder, Vector.empty[S3Xml]) :: stack
              case XMLStreamConstants.CHARACTERS | XMLStreamConstants.CDATA =>
                stack.headOption.foreach(_._2.append(reader.getText))
              case XMLStreamConstants.END_ELEMENT =>
                val (name, text, children) = stack.head
                val node                   = S3Xml(name, text.toString.trim, children)
                stack = stack.tail
                stack match
                  case (parentName, parentText, siblings) :: rest => stack = (parentName, parentText, siblings :+ node) :: rest
                  case Nil                                        => result = Some(node)
              case _ => ()
          result
        finally reader.close()
      }.toOption.flatten

/** An S3 error answer: `<Error><Code>NoSuchKey</Code><Message>…</Message></Error>`. */
private[s3] final case class S3Error(status: Int, code: String, message: String, region: Option[String])

private[s3] object S3Error:
  def of(status: Int, body: Array[Byte], region: Option[String]): S3Error =
    S3Xml.parse(body).filter(_.name == "Error") match
      case Some(error) =>
        S3Error(status, error.textOf("Code").getOrElse(""), error.textOf("Message").getOrElse(""), region.orElse(error.textOf("Region")))
      case None => S3Error(status, "", "", region)
