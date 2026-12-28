package cl.familiarenacer.sga

import cl.familiarenacer.sga.api.ServidorSga
import cl.familiarenacer.sga.api.routes.PersonasRoutes
import cl.familiarenacer.sga.modelos.{Entidad, PersonaNatural}
import cl.familiarenacer.sga.repositorios.EntidadRepository
import java.net.{InetSocketAddress, URI}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.file.Files
import org.scalatest.funsuite.AnyFunSuite
import play.api.libs.json.Json
import scala.jdk.CollectionConverters._
import scala.util.Using

/** Levanta unas rutas en un puerto libre y les envía peticiones HTTP reales. */
object ServidorDePrueba {
  class Http(base: String) {
    private val cliente = HttpClient.newHttpClient()
    private def pedir(metodo: String, ruta: String, tipo: String, cuerpo: String): HttpResponse[String] = cliente.send(
      HttpRequest.newBuilder(URI.create(base + ruta)).header("Content-Type", tipo).method(metodo, HttpRequest.BodyPublishers.ofString(cuerpo)).build(),
      HttpResponse.BodyHandlers.ofString())
    def enviar(metodo: String, ruta: String, cuerpo: String = ""): HttpResponse[String] = pedir(metodo, ruta, "application/json", cuerpo)
    def formulario(ruta: String, campos: Seq[(String, String)], archivo: Option[(String, String, String)] = None): HttpResponse[String] = {
      val partes = campos.map { case (k, v) => s"""Content-Disposition: form-data; name="$k"\r\n\r\n$v""" } ++
        archivo.map { case (campo, nombre, contenido) =>
          s"""Content-Disposition: form-data; name="$campo"; filename="$nombre"\r\nContent-Type: application/octet-stream\r\n\r\n$contenido"""
        }
      pedir("POST", ruta, "multipart/form-data; boundary=limite", partes.map(p => s"--limite\r\n$p\r\n").mkString + "--limite--\r\n")
    }
  }

  def conRutas[A](rutas: castor.Context => cask.Logger => cask.Routes)(f: Http => A): A = {
    val app = new ServidorSga { val allRoutes = Seq(rutas(actorContext)(log)) }
    val server = io.undertow.Undertow.builder().addHttpListener(0, "127.0.0.1").setHandler(app.defaultHandler).build()
    server.start()
    try f(new Http(s"http://127.0.0.1:${server.getListenerInfo.get(0).getAddress.asInstanceOf[InetSocketAddress].getPort}"))
    finally { server.stop(); app.executionContext.shutdown() }
  }
}

class PersonasRoutesSpec extends AnyFunSuite {
  private class RepoFalso extends EntidadRepository(null) {
    var guardadas: Map[Int, (Entidad, PersonaNatural)] = Map.empty
    override def registrarPersonaNatural(persona: PersonaNatural, entidad: Entidad): Long = {
      val id = guardadas.size + 1
      guardadas += id -> (entidad.copy(id = id) -> persona.copy(entidadId = id))
      id.toLong
    }
    override def obtenerPersonaCompleta(id: Int): Option[(Entidad, PersonaNatural)] = guardadas.get(id)
    override def actualizarFotoPersona(id: Int, foto: Option[String]): Long = {
      guardadas = guardadas.updatedWith(id)(_.map { case (e, p) => e -> p.copy(fotoUrl = foto) }); 1L
    }
    override def actualizarPersonaNatural(id: Int, persona: PersonaNatural, entidad: Entidad): Long =
      if (guardadas.contains(id)) { guardadas += id -> (entidad -> persona); 2L } else 0L
  }

  test("crear, editar y cambiar la foto de una persona por HTTP") {
    val repo = new RepoFalso
    val dir = Files.createTempDirectory("fotos-test")
    def archivos = Using.resource(Files.list(dir))(_.iterator().asScala.map(_.getFileName.toString).toSet)
    ServidorDePrueba.conRutas(implicit cc => implicit log => new PersonasRoutes(repo, null, dir)) { http =>
      val creada = http.formulario("/api/personas", Seq("nombres" -> "Ana", "apellidos" -> "Pérez", "fechaNacimiento" -> "1990-02-03", "sector" -> " "),
        Some(("foto", "ana.JPEG", "imagen")))
      assert(creada.statusCode() == 201 && (Json.parse(creada.body()) \ "id").as[Int] == 1)
      val (entidad, persona) = repo.guardadas(1)
      assert(entidad.tipoEntidad.contains("PersonaNatural") && entidad.sector.isEmpty && entidad.createdAt.nonEmpty)
      assert(persona.fechaNacimiento.map(_.toString).contains("1990-02-03") && persona.fotoUrl.contains("/api/personas/1/foto"))
      assert(archivos == Set("persona_1.jpg") && http.enviar("GET", "/api/personas/1/foto").body() == "imagen")

      assert(http.formulario("/api/personas/1/foto", Nil, Some(("foto", "x.gif", "gif"))).statusCode() == 400)
      assert(http.formulario("/api/personas/1/foto", Seq("otro" -> "x")).statusCode() == 400 && archivos == Set("persona_1.jpg"))
      assert(http.formulario("/api/personas/1/foto", Nil, Some(("foto", "ana.png", "otra"))).statusCode() == 200 && archivos == Set("persona_1.png"))
      assert(http.enviar("DELETE", "/api/personas/1/foto").statusCode() == 200 && archivos.isEmpty)
      assert(http.enviar("GET", "/api/personas/1/foto").statusCode() == 404 && http.enviar("GET", "/api/personas/9/foto").statusCode() == 404)

      assert(http.enviar("POST", "/api/personas", """{"nombres":"Luis","rut":"1-9"}""").statusCode() == 201)
      assert(http.enviar("PUT", "/api/personas/2", """{"id":2,"tipoEntidad":"PersonaNatural","nombres":"Luis Alberto","comuna":"Lota"}""").statusCode() == 200)
      assert(repo.guardadas(2)._2.nombres == "Luis Alberto" && repo.guardadas(2)._1.comuna.contains("Lota"))
    }
  }

  test("los datos inválidos responden 400 con un mensaje, no 500") {
    ServidorDePrueba.conRutas(implicit cc => implicit log => new PersonasRoutes(new RepoFalso, null, Files.createTempDirectory("fotos-test"))) { http =>
      assert(http.enviar("POST", "/api/personas", "{").statusCode() == 400)
      assert(http.formulario("/api/personas", Seq("nombres" -> "Ana", "gestorId" -> "x")).statusCode() == 400)
      Seq("{", "{}").foreach { cuerpo =>
        val r = http.enviar("PUT", "/api/personas/1", cuerpo)
        assert(r.statusCode() == 400 && (Json.parse(r.body()) \ "error").as[String].nonEmpty)
      }
      assert(http.enviar("PUT", "/api/personas/1", """{"nombres":"Ana"}""").statusCode() == 404)
    }
  }

  test("un método no publicado sigue siendo 405 y una ruta inexistente 404") {
    ServidorDePrueba.conRutas(implicit cc => implicit log => new PersonasRoutes(null, null)) { http =>
      assert(http.enviar("PATCH", "/api/personas").statusCode() == 405)
      assert(http.enviar("OPTIONS", "/api/no-existe").statusCode() == 404)
    }
  }
}
