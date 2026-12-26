package cl.familiarenacer.sga.auth

import cl.familiarenacer.sga.modelos.{AccesosUsuario, TipoAcceso}
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.jwk.source.{JWKSource, JWKSourceBuilder}
import com.nimbusds.jose.proc.{JWSVerificationKeySelector, SecurityContext}
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.proc.{DefaultJWTClaimsVerifier, DefaultJWTProcessor}

import java.net.URL
import scala.jdk.CollectionConverters._
import scala.util.Try

/** Persona que hace la llamada, sacada del token de Authentik ya verificado, con lo que tiene compartido en esta petición. */
case class UsuarioSesion(sub: String, username: String, nombre: String, email: String, grupos: Set[String],
                         accesos: AccesosUsuario = AccesosUsuario()) {
  def esAdmin: Boolean = grupos.exists(Autenticacion.gruposAdmin.contains)
  def esOperador: Boolean = esAdmin || grupos.exists(Autenticacion.gruposOperacion.contains)
  def tieneSeccion(seccion: String): Boolean = esAdmin || (esOperador && accesos.secciones(seccion))
  def tieneRegistro(tipo: String, id: Int): Boolean = esAdmin || (esOperador && accesos.registros(tipo)(id))
  def tieneAlgunRegistro: Boolean = esAdmin || (esOperador && (accesos.eventos.nonEmpty || accesos.campanas.nonEmpty))
  /** Texto para auditoría: "Nombre <correo>". */
  def etiqueta: String = if (email.nonEmpty) s"$nombre <$email>" else nombre
}

/** Qué exige una ruta. Un administrador cumple cualquiera; un miembro, según lo que tenga compartido. */
sealed trait Requisito {
  /** Si no se pudieron leer los accesos de la persona, no se puede responder. */
  def dependeDeAccesos: Boolean = this match {
    case Requisito.Publico | Requisito.Operador | Requisito.Admin => false
    case _ => true
  }
}
object Requisito {
  case object Publico extends Requisito
  case object Operador extends Requisito
  case object Admin extends Requisito
  /** Cualquier miembro, pero la respuesta sale de lo que tiene compartido. */
  case object Compartidos extends Requisito
  /** Una sección completa (entidades, familias, catalogo, cuentas). */
  case class Seccion(seccion: String) extends Requisito
  /** Un evento o una campaña en particular. */
  case class Registro(tipo: String, id: Int) extends Requisito
  /** Vínculos de una persona: cualquier evento o campaña compartido, o una de las secciones. */
  case class GrupoPersona(secciones: Set[String]) extends Requisito
}

/**
 * Verifica los tokens de acceso que el frontend recibe de Authentik (proveedor "sga-renacer").
 *
 * El token es un JWT firmado con RS256; la clave pública sale del JWKS del proveedor y se
 * cachea. Se revisa firma, emisor, audiencia (client id), vencimiento y que tenga `sub`.
 * Los grupos vienen en el claim `groups` (mapping "profile" de Authentik).
 */
object Autenticacion {

  val issuer: String = sys.env.getOrElse("AUTHENTIK_ISSUER", "https://auth.slaksis.com/application/o/sga-renacer/")
  val clientId: String = sys.env.getOrElse("AUTHENTIK_CLIENT_ID", "sga-renacer-frontend")

  /** enforce: rechaza sin token válido. log: deja pasar y solo avisa (para desplegar sin cortar). off: no revisa. */
  val modo: String = sys.env.getOrElse("AUTH_MODE", "enforce").trim.toLowerCase

  val gruposAdmin: Set[String] = Set(sys.env.getOrElse("AUTHENTIK_ADMIN_GROUP", "renacer-admin"), "renacer-admins")
  val gruposOperacion: Set[String] = Set(sys.env.getOrElse("AUTHENTIK_MEMBER_GROUP", "renacer-miembros"))

  private lazy val fuenteClaves: JWKSource[SecurityContext] =
    JWKSourceBuilder.create[SecurityContext](new URL(issuer.stripSuffix("/") + "/jwks/")).retrying(true).build()

  private lazy val procesador = crearProcesador(fuenteClaves, issuer, clientId)

  /** Separado para poder probarlo con claves locales. */
  def crearProcesador(fuente: JWKSource[SecurityContext], emisor: String, audiencia: String): DefaultJWTProcessor[SecurityContext] = {
    val proc = new DefaultJWTProcessor[SecurityContext]()
    proc.setJWSKeySelector(new JWSVerificationKeySelector[SecurityContext](
      Set(JWSAlgorithm.RS256, JWSAlgorithm.ES256).asJava, fuente
    ))
    proc.setJWTClaimsSetVerifier(new DefaultJWTClaimsVerifier[SecurityContext](
      audiencia,
      new JWTClaimsSet.Builder().issuer(emisor).build(),
      Set("sub", "exp", "iat").asJava
    ))
    proc
  }

  /** Lee "Authorization: Bearer <jwt>" y devuelve el usuario o el motivo del rechazo. */
  def validar(header: Option[String], proc: DefaultJWTProcessor[SecurityContext] = procesador): Either[String, UsuarioSesion] = {
    val token = header.map(_.trim).filter(_.regionMatches(true, 0, "Bearer ", 0, 7)).map(_.drop(7).trim).filter(_.nonEmpty)
    token match {
      case None => Left("Falta iniciar sesión")
      case Some(jwt) =>
        Try(proc.process(jwt, null)).toEither.left.map(_ => "Sesión inválida o vencida").map(usuarioDesde)
    }
  }

  def usuarioDesde(claims: JWTClaimsSet): UsuarioSesion = {
    def texto(nombre: String) = Option(claims.getStringClaim(nombre)).getOrElse("")
    val grupos = Option(claims.getStringListClaim("groups")).map(_.asScala.toSet).getOrElse(Set.empty)
    UsuarioSesion(
      sub = claims.getSubject,
      username = texto("preferred_username"),
      nombre = Option(texto("name")).filter(_.nonEmpty).getOrElse(texto("preferred_username")),
      email = texto("email"),
      grupos = grupos
    )
  }

  // ===== Reglas por ruta =====

  private val publicas: Seq[(String, scala.util.matching.Regex)] = Seq(
    // Se cargan como <img> o enlace directo, que no pueden enviar el token.
    "GET" -> "^/api/personas/\\d+/foto$".r,
    "GET" -> "^/api/ingresos/compra/boleta/\\d+/download$".r,
    // Metadatos OAuth del servidor MCP (RFC 9728): el cliente los lee antes de tener token.
    "GET" -> "^/\\.well-known/oauth-protected-resource(/mcp)?$".r,
    // Fachada de autorización para clientes MCP: metadatos y registro dinámico (siempre el cliente público).
    "GET" -> "^/\\.well-known/(oauth-authorization-server|openid-configuration)$".r,
    "POST" -> "^/oauth/register$".r,
    // GET /mcp solo responde 405 (no hay SSE).
    "GET" -> "^/mcp$".r
  )

  private val lectura = Set("GET")
  private val todos = Set("GET", "POST", "PUT", "PATCH", "DELETE")
  private val operacion = Set("GET", "POST", "PUT")

  /** Vale la primera regla que calza. Una ruta de /api que no esté aquí es solo de administración. */
  private val reglas: Seq[(Set[String], scala.util.matching.Regex, Requisito)] = Seq(
    (lectura, "^/api/(accesos/mios|asistencia/eventos|campanas)$".r, Requisito.Compartidos),

    // Operación diaria. Sin la sección, los listados devuelven solo los datos mínimos (ver cada handler).
    (lectura, "^/api/(entidades|personas|cuentas)$".r, Requisito.Operador),
    (Set("POST"), "^/api/personas/rapida$".r, Requisito.Operador),
    (Set("GET", "POST"), "^/api/personas/[^/]+/huellas$".r, Requisito.Operador),
    (lectura, "^/api/huellero/estado$".r, Requisito.Operador),
    (lectura, "^/api/ubicaciones/.*$".r, Requisito.Operador),
    (Set("GET", "POST"), "^/api/catalogo$".r, Requisito.Operador),
    (lectura, "^/api/catalogo/.*$".r, Requisito.Operador),
    (Set("PUT"), "^/api/ingresos/[^/]+$".r, Requisito.Admin),
    (Set("PUT"), "^/api/egresos/[^/]+$".r, Requisito.Admin),
    (Set("POST"), "^/api/(ingresos|egresos)/[^/]+/anular$".r, Requisito.Admin),
    (Set("POST"), "^/api/solicitudes/[^/]+/entregar$".r, Requisito.Admin),
    (Set("DELETE"), "^/api/tareas/[^/]+/vinculos/[^/]+/[^/]+$".r, Requisito.Operador),
    (operacion, "^/api/(ingresos|egresos|solicitudes|tareas)(/.*)?$".r, Requisito.Operador),

    // Lo que necesitan las pantallas de un evento o campaña para agregar a una persona con su grupo.
    (lectura, "^/api/personas/[^/]+/(apoderados|personas-a-cargo)$".r, Requisito.GrupoPersona(Set(TipoAcceso.Entidades))),
    (lectura, "^/api/personas/[^/]+/familias$".r, Requisito.GrupoPersona(Set(TipoAcceso.Entidades, TipoAcceso.Familias))),

    // Secciones completas.
    (todos, "^/api/(entidades|personas|instituciones|etiquetas|beneficiarios|colaboradores|trabajadores|directivos|huellero)(/.*)?$".r,
      Requisito.Seccion(TipoAcceso.Entidades)),
    (todos, "^/api/familias(/.*)?$".r, Requisito.Seccion(TipoAcceso.Familias)),
    (todos, "^/api/catalogo(/.*)?$".r, Requisito.Seccion(TipoAcceso.Catalogo)),
    (todos, "^/api/cuentas(/.*)?$".r, Requisito.Seccion(TipoAcceso.Cuentas))
  )

  private val evento = "^/api/asistencia/eventos/([^/]+)(?:/.*)?$".r
  private val campana = "^/api/campanas/([^/]+)(?:/.*)?$".r

  def requisito(metodo: String, ruta: String): Requisito = {
    val m = metodo.toUpperCase
    def registro(tipo: String, id: String) = id.toIntOption.fold[Requisito](Requisito.Admin)(Requisito.Registro(tipo, _))
    if (m == "OPTIONS") Requisito.Publico
    else if (publicas.exists { case (pm, r) => pm == m && r.matches(ruta) }) Requisito.Publico
    else if (!ruta.startsWith("/api/")) Requisito.Operador
    else ruta match {
      case evento(id) => registro(TipoAcceso.Evento, id)
      case campana(id) => registro(TipoAcceso.Campana, id)
      case _ => reglas.collectFirst { case (ms, r, req) if ms(m) && r.matches(ruta) => req }.getOrElse(Requisito.Admin)
    }
  }

  /** Permiso para un usuario ya autenticado: None si puede pasar, o el mensaje de rechazo. */
  def autorizar(usuario: UsuarioSesion, req: Requisito): Option[String] = {
    def exigir(puede: Boolean, motivo: String) = if (puede) None else Some(motivo)
    req match {
      case Requisito.Publico => None
      case Requisito.Admin => exigir(usuario.esAdmin, "Solo un administrador puede hacer esto")
      case _ if !usuario.esOperador => Some("Tu cuenta no tiene acceso al SGA")
      case Requisito.Operador | Requisito.Compartidos => None
      case Requisito.Seccion(s) => exigir(usuario.tieneSeccion(s), s"No tienes acceso a esta sección ($s). Pide a un administrador que la comparta contigo.")
      case Requisito.Registro(tipo, id) => exigir(usuario.tieneRegistro(tipo, id),
        if (tipo == TipoAcceso.Evento) "No tienes acceso a este evento. Pide a un administrador que lo comparta contigo."
        else "No tienes acceso a esta campaña. Pide a un administrador que la comparta contigo.")
      case Requisito.GrupoPersona(secciones) => exigir(usuario.tieneAlgunRegistro || secciones.exists(usuario.tieneSeccion),
        "Necesitas un evento, una campaña o la sección compartida para ver esto")
    }
  }

  // ===== Usuario de la petición en curso =====

  private val actualTL = new ThreadLocal[Option[UsuarioSesion]] { override def initialValue() = None }
  def actual: Option[UsuarioSesion] = actualTL.get()
  /** Sin usuario identificado (AUTH_MODE log u off) no se filtra nada. */
  def tieneSeccion(seccion: String): Boolean = actual.forall(_.tieneSeccion(seccion))
  def tieneRegistro(tipo: String, id: Int): Boolean = actual.forall(_.tieneRegistro(tipo, id))
  private[auth] def conUsuario[T](usuario: Option[UsuarioSesion])(f: => T): T = {
    actualTL.set(usuario)
    try f finally actualTL.remove()
  }
}
