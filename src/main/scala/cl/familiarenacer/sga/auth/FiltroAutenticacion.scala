package cl.familiarenacer.sga.auth

import cask.model.{Request, Response}
import cask.router.Result
import cl.familiarenacer.sga.api.ApiSupport
import cl.familiarenacer.sga.mcp.ConfigMcp
import cl.familiarenacer.sga.modelos.AccesosUsuario
import play.api.libs.json.Json

import java.net.URLDecoder
import scala.util.control.NonFatal

/**
 * Decorador global (SgaApiApp.mainDecorators): toda ruta exige un token válido de Authentik
 * salvo las públicas, y según la ruta ser administrador o tenerla compartida. Ver Autenticacion.requisito.
 */
class FiltroAutenticacion(accesosDe: String => AccesosUsuario = _ => AccesosUsuario(),
                          validar: Option[String] => Either[String, UsuarioSesion] = Autenticacion.validar(_)) extends cask.RawDecorator with ApiSupport {

  /** Misma lectura de la ruta que hace cask al despachar: `/api//personas/` es `/api/personas`. */
  private def rutaDespachada(uri: String): String =
    uri.split('/').filter(_.nonEmpty).map(URLDecoder.decode(_, "UTF-8").replace("/", "%2F")).mkString("/", "/", "")

  /** Se consulta en cada petición. Si falla no se concede nada, y lo que dependa de los accesos responde 503. */
  private def conAccesos(u: UsuarioSesion): UsuarioSesion =
    if (u.esAdmin || !u.esOperador) u
    else try u.copy(accesos = accesosDe(u.sub)) catch {
      case NonFatal(e) => println(s"[auth] no se pudieron leer los accesos compartidos: ${e.getMessage}"); u.copy(accesos = AccesosUsuario.noDisponibles)
    }

  def wrapFunction(ctx: Request, delegate: Delegate): Result[Response.Raw] = {
    val metodo = ctx.exchange.getRequestMethod.toString
    val ruta = rutaDespachada(ctx.exchange.getRequestURI)
    val requisito = Autenticacion.requisito(metodo, ruta)

    if (metodo.equalsIgnoreCase("OPTIONS")) {
      // Preflight CORS: se responde aquí, sin pasar por el endpoint. Los handlers @cask.options no
      // declaran parámetros, así que cask rechazaba con 400 "Unknown argument" cualquier preflight
      // con query string (p. ej. OPTIONS /api/entidades?q=juan), y el navegador bloqueaba el GET.
      Result.Success(corsOptions())
    } else if (Autenticacion.modo == "off" || requisito == Requisito.Publico) {
      delegate(ctx, Map())
    } else {
      val header = Option(ctx.exchange.getRequestHeaders.getFirst("Authorization"))
      val resultado: Either[(Int, String), UsuarioSesion] =
        validar(header).map(conAccesos).left.map(401 -> _).flatMap { usuario =>
          if (requisito.dependeDeAccesos && !usuario.accesos.disponibles) Left(503 -> AccesosUsuario.mensajeNoDisponibles)
          else Autenticacion.autorizar(usuario, requisito).map(403 -> _).toLeft(usuario)
        }

      resultado match {
        case Right(usuario) => Autenticacion.conUsuario(Some(usuario))(delegate(ctx, Map()))
        case Left((codigo, motivo)) if Autenticacion.modo == "log" =>
          println(s"[auth] (modo log) $metodo $ruta dejaría $codigo: $motivo")
          delegate(ctx, Map())
        case Left((401, motivo)) if ConfigMcp.esRutaMcp(ruta) =>
          // MCP (RFC 9728 §5.1): el cliente descubre el servidor de autorización desde este header.
          val r = respond(Json.obj("error" -> motivo), 401)
          Result.Success(r.copy(headers = r.headers :+ ("WWW-Authenticate" -> s"""Bearer resource_metadata="${ConfigMcp.urlMetadatos(ConfigMcp.urlPublica())}"""")))
        case Left((codigo, motivo)) =>
          Result.Success(respond(Json.obj("error" -> motivo), codigo))
      }
    }
  }
}
