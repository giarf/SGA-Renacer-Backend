package cl.familiarenacer.sga.api

import io.undertow.server.handlers.form.{FormData, FormParserFactory}
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters._
import scala.util.Using

/** Subida y descarga de archivos guardados en disco (boletas y fotos). */
trait ArchivosSupport { this: ApiSupport =>

  protected def isMultipart(request: cask.Request): Boolean =
    Option(request.exchange.getRequestHeaders.getFirst("Content-Type")).exists(_.toLowerCase.startsWith("multipart/form-data"))

  /** Lee el formulario; sus archivos temporales existen solo mientras corre `f`. */
  protected def conFormulario[A](request: cask.Request)(f: FormData => A): A = {
    val parser = FormParserFactory.builder().build().createParser(request.exchange)
    if (parser == null) throw new IllegalArgumentException("No se pudo inicializar parser multipart")
    try f(parser.parseBlocking()) finally parser.close()
  }

  /** Nombre original y ruta temporal del archivo adjunto en `campo`, si viene. */
  protected def adjunto(formData: FormData, campo: String): Option[(String, Path)] =
    Option(formData.getFirst(campo)).filter(_.isFile).map { valor =>
      val path = Option(valor.getPath).orElse(Option(valor.getFile).map(_.toPath)).filter(Files.exists(_))
        .getOrElse(throw new IllegalArgumentException(s"No se pudo leer el archivo adjunto en '$campo'"))
      Option(valor.getFileName).getOrElse("").trim -> path
    }

  /** Archivos de `dir` cuyo nombre cumple `nombre`; solo a esos se les consulta el tipo en disco. */
  protected def archivosEn(dir: Path)(nombre: String => Boolean): List[Path] =
    if (!Files.isDirectory(dir)) Nil
    else Using.resource(Files.list(dir))(_.iterator().asScala.filter(p => nombre(p.getFileName.toString) && Files.isRegularFile(p)).toList)

  protected def servirArchivo(path: Path): cask.model.Response.Raw = cask.model.StaticFile(
    path = path.toString,
    headers = Seq(
      "Content-Type" -> Option(Files.probeContentType(path)).getOrElse("application/octet-stream"),
      "Content-Disposition" -> s"""inline; filename="${path.getFileName.toString.replace("\"", "")}""""
    ) ++ Cors.headers
  )
}
