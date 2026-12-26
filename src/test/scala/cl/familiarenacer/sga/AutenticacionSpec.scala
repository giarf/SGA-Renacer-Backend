package cl.familiarenacer.sga

import cl.familiarenacer.sga.auth.{Autenticacion, Requisito, UsuarioSesion}
import cl.familiarenacer.sga.modelos.{AccesosUsuario, TipoAcceso}
import cl.familiarenacer.sga.usuarios.{AuthentikAdmin, AuthentikError, AuthentikHttp}
import com.nimbusds.jose.crypto.{MACSigner, RSASSASigner}
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jose.jwk.source.ImmutableJWKSet
import com.nimbusds.jose.jwk.{JWKSet, RSAKey}
import com.nimbusds.jose.proc.SecurityContext
import com.nimbusds.jose.{JWSAlgorithm, JWSHeader}
import com.nimbusds.jwt.{JWTClaimsSet, SignedJWT}
import org.scalatest.funsuite.AnyFunSuite
import play.api.libs.json._

import java.util.Date
import scala.collection.mutable
import scala.jdk.CollectionConverters._

class AutenticacionSpec extends AnyFunSuite {

  private val emisor = "https://auth.example.test/application/o/sga-renacer/"
  private val cliente = "sga-renacer-frontend"
  private val clave: RSAKey = new RSAKeyGenerator(2048).keyID("prueba").generate()
  private val procesador = Autenticacion.crearProcesador(new ImmutableJWKSet[SecurityContext](new JWKSet(clave.toPublicJWK)), emisor, cliente)

  private def token(
    iss: String = emisor,
    aud: String = cliente,
    venceEnSeg: Long = 3600,
    grupos: Seq[String] = Seq("renacer-miembros"),
    firmante: RSAKey = clave
  ): String = {
    val ahora = System.currentTimeMillis()
    val claims = new JWTClaimsSet.Builder()
      .issuer(iss).audience(aud).subject("abc123")
      .issueTime(new Date(ahora)).expirationTime(new Date(ahora + venceEnSeg * 1000))
      .claim("preferred_username", "maria").claim("name", "María Pérez").claim("email", "maria@renacer.cl")
      .claim("groups", grupos.asJava)
      .build()
    val jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(firmante.getKeyID).build(), claims)
    jwt.sign(new RSASSASigner(firmante))
    jwt.serialize()
  }

  private def validar(t: String) = Autenticacion.validar(Some(s"Bearer $t"), procesador)

  test("acepta un token válido y lee nombre, correo y grupos") {
    val u = validar(token(grupos = Seq("renacer-admin", "familia"))).toOption.get
    assert(u.sub == "abc123" && u.nombre == "María Pérez" && u.email == "maria@renacer.cl")
    assert(u.esAdmin && u.esOperador)
  }

  test("rechaza sin token, vencido, de otro emisor, de otra app, firmado con otra clave o con HS256") {
    assert(Autenticacion.validar(None, procesador).isLeft)
    assert(Autenticacion.validar(Some("Basic abc"), procesador).isLeft)
    assert(validar(token(venceEnSeg = -120)).isLeft)
    assert(validar(token(iss = "https://otro.test/")).isLeft)
    assert(validar(token(aud = "otra-app")).isLeft)
    assert(validar(token(firmante = new RSAKeyGenerator(2048).keyID("prueba").generate())).isLeft)

    val hs = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256),
      new JWTClaimsSet.Builder().issuer(emisor).audience(cliente).subject("x")
        .issueTime(new Date()).expirationTime(new Date(System.currentTimeMillis() + 60000)).build())
    hs.sign(new MACSigner("0123456789abcdef0123456789abcdef"))
    assert(validar(hs.serialize()).isLeft)
  }

  private val miembro = UsuarioSesion("1", "ana", "Ana", "", Set("renacer-miembros"))
  private def con(accesos: AccesosUsuario) = miembro.copy(accesos = accesos)
  private def puede(u: UsuarioSesion, metodo: String, ruta: String) = Autenticacion.autorizar(u, Autenticacion.requisito(metodo, ruta)).isEmpty

  test("reglas por ruta: públicas, de administración, de operación diaria y compartidas") {
    import Requisito._
    val entidades = Seccion("entidades")
    assert(Autenticacion.requisito("OPTIONS", "/api/usuarios") == Publico)
    assert(Autenticacion.requisito("GET", "/api/personas/12/foto") == Publico)
    assert(Autenticacion.requisito("GET", "/api/personas") == Operador)
    assert(Autenticacion.requisito("GET", "/api/personas/12") == entidades)
    assert(Autenticacion.requisito("POST", "/api/ingresos/donacion-bienes") == Operador)
    assert(Autenticacion.requisito("POST", "/api/solicitudes") == Operador)
    for ((metodo, ruta) <- Seq("PUT" -> "/api/tareas/3", "PUT" -> "/api/tareas/3/mover",
      "POST" -> "/api/tareas/3/temporizador/iniciar", "POST" -> "/api/tareas/3/temporizador/detener"))
      assert(Autenticacion.requisito(metodo, ruta) == Operador, ruta)
    assert(Autenticacion.requisito("DELETE", "/api/tareas/3/vinculos/campana/7") == Operador)
    for (ruta <- Seq("/api/tareas/3", "/api/tareas/3/vinculos", "/api/tareas/3/vinculos/campana", "/api/tareas/3/vinculos/campana/7/8"))
      assert(Autenticacion.requisito("DELETE", ruta) == Admin, ruta)
    assert(Autenticacion.requisito("POST", "/api/solicitudes/3/entregar") == Admin)
    assert(Autenticacion.requisito("POST", "/api/ingresos/3/anular") == Admin)
    assert(Autenticacion.requisito("PUT", "/api/ingresos/3") == Admin)
    assert(Autenticacion.requisito("PUT", "/api/egresos/3") == Admin)
    assert(Autenticacion.requisito("DELETE", "/api/egresos/3") == Admin)
    assert(Autenticacion.requisito("GET", "/api/usuarios") == Admin)
    assert(Autenticacion.requisito("DELETE", "/api/personas/3") == entidades)
    assert(Autenticacion.requisito("POST", "/api/personas/3/foto") == entidades)
    assert(Autenticacion.requisito("DELETE", "/api/personas/3/foto") == entidades)
    assert(Autenticacion.requisito("POST", "/api/personas/3/huellas") == Operador)
    assert(Autenticacion.requisito("DELETE", "/api/personas/3/huellas/1") == entidades)
    assert(Autenticacion.requisito("DELETE", "/api/campanas/1/participantes/438/padrinos/523") == Registro("campana", 1))
    assert(Autenticacion.requisito("DELETE", "/api/campanas/1/participantes/438") == Registro("campana", 1))
    assert(Autenticacion.requisito("DELETE", "/api/asistencia/eventos/7") == Registro("evento_asistencia", 7))
    assert(Autenticacion.requisito("POST", "/api/campanas") == Admin)
    assert(Autenticacion.requisito("POST", "/api/asistencia/eventos") == Admin)
    assert(Autenticacion.requisito("GET", "/api/cuentas") == Operador)
    assert(Autenticacion.requisito("GET", "/api/cuentas/1") == Seccion("cuentas"))
    assert(Autenticacion.requisito("POST", "/api/cuentas") == Seccion("cuentas"))
    assert(Autenticacion.requisito("PUT", "/api/catalogo/1") == Seccion("catalogo"))
    assert(Autenticacion.requisito("POST", "/api/catalogo") == Operador)
    assert(Autenticacion.requisito("POST", "/api/personas") == entidades)
    assert(Autenticacion.requisito("POST", "/api/personas/rapida") == Operador)
    assert(Autenticacion.requisito("GET", "/api/accesos/mios") == Compartidos)
    assert(Autenticacion.requisito("GET", "/api/asistencia/eventos") == Compartidos && Autenticacion.requisito("GET", "/api/campanas") == Compartidos)
    assert(Seq(Compartidos, entidades, Registro("campana", 1), GrupoPersona(Set("entidades"))).forall(_.dependeDeAccesos))
    assert(Seq(Publico, Operador, Admin).forall(!_.dependeDeAccesos))
    for ((m, r) <- Seq("GET" -> "/api/accesos", "GET" -> "/api/accesos/usuarios", "POST" -> "/api/accesos", "DELETE" -> "/api/accesos/1", "GET" -> "/api/algo-nuevo"))
      assert(Autenticacion.requisito(m, r) == Admin, s"$m $r")
  }

  test("un miembro no pasa rutas de admin y alguien sin grupos del SGA no pasa ninguna") {
    val externo = UsuarioSesion("2", "luis", "Luis", "", Set("familia"), AccesosUsuario(Set("entidades"), Set(1), Set(1)))
    assert(Autenticacion.autorizar(miembro, Requisito.Operador).isEmpty)
    assert(Autenticacion.autorizar(miembro, Requisito.Admin).isDefined)
    for (r <- Seq(Requisito.Operador, Requisito.Admin, Requisito.Seccion("entidades"), Requisito.Registro("campana", 1), Requisito.GrupoPersona(Set("entidades"))))
      assert(Autenticacion.autorizar(externo, r).isDefined, r)
  }

  test("lo compartido abre solo ese evento, campaña o sección, y nunca permite compartir") {
    val evento = con(AccesosUsuario(eventos = Set(1)))
    assert(puede(evento, "GET", "/api/asistencia/eventos/1") && puede(evento, "DELETE", "/api/asistencia/eventos/1"))
    assert(puede(evento, "POST", "/api/asistencia/eventos/1/huella") && puede(evento, "GET", "/api/personas/3/familias"))
    for ((m, r) <- Seq("GET" -> "/api/asistencia/eventos/2", "GET" -> "/api/campanas/1", "POST" -> "/api/asistencia/eventos", "GET" -> "/api/personas/3",
      "PUT" -> "/api/personas/3/apoderados/4", "DELETE" -> "/api/personas/3/apoderados/4", "GET" -> "/api/familias"))
      assert(!puede(evento, m, r), s"$m $r")
    assert(!puede(miembro, "GET", "/api/personas/3/apoderados") && !puede(miembro, "GET", "/api/personas/3/familias"))
    val familias = con(AccesosUsuario(Set("familias")))
    assert(puede(familias, "DELETE", "/api/familias/1") && puede(familias, "GET", "/api/personas/3/familias") && !puede(familias, "GET", "/api/personas/3/apoderados"))
    val todo = con(AccesosUsuario(TipoAcceso.secciones, Set(1), Set(1)))
    for ((m, r) <- Seq("POST" -> "/api/personas", "PUT" -> "/api/catalogo/1", "DELETE" -> "/api/cuentas/1", "DELETE" -> "/api/etiquetas/1", "GET" -> "/api/beneficiarios"))
      assert(puede(todo, m, r), s"$m $r")
    for ((m, r) <- Seq("POST" -> "/api/accesos", "DELETE" -> "/api/accesos/1", "GET" -> "/api/usuarios", "POST" -> "/api/campanas", "PUT" -> "/api/ingresos/1"))
      assert(!puede(todo, m, r), s"$m $r")
  }

  // ===== Alcance de la administración de usuarios =====

  /** Authentik simulado: grupos fijos y usuarios en memoria; registra las llamadas que modifican. */
  private class AuthentikFalso(usuarios: Map[Int, JsObject]) extends AuthentikHttp {
    val escrituras = mutable.Buffer.empty[String]
    private val grupos = Seq("renacer-miembros" -> "g-miembros", "renacer-admin" -> "g-admin", "renacer-puerta" -> "g-puerta")
    def enviar(metodo: String, ruta: String, cuerpo: Option[JsValue]): (Int, String) = {
      if (metodo != "GET") escrituras += s"$metodo $ruta"
      if (ruta.startsWith("/core/groups/?")) {
        val nombre = java.net.URLDecoder.decode(ruta.split("search=")(1).takeWhile(_ != '&'), "UTF-8")
        val r = grupos.collect { case (n, pk) if n == nombre => Json.obj("name" -> n, "pk" -> pk) }
        200 -> Json.obj("results" -> r).toString
      } else if (ruta.matches("^/core/users/\\d+/$") && metodo == "GET") {
        usuarios.get(ruta.split("/")(3).toInt).map(u => 200 -> u.toString).getOrElse(404 -> """{"detail":"No encontrado"}""")
      } else 204 -> ""
    }
  }

  private def usuario(pk: Int, username: String, grupos: Seq[String], path: String = "renacer", superuser: Boolean = false) =
    Json.obj("pk" -> pk, "username" -> username, "name" -> username, "email" -> s"$username@x.cl", "is_active" -> true,
      "groups" -> grupos, "path" -> path, "is_superuser" -> superuser, "type" -> "internal")

  test("no toca a akadmin, a superusuarios ni a quien no es miembro; sí a miembros de cualquier carpeta") {
    val falso = new AuthentikFalso(Map(
      1 -> usuario(1, "akadmin", Seq("g-admins-authentik"), path = "users", superuser = true),
      2 -> usuario(2, "otro", Seq("g-otro"), path = "users"),
      3 -> usuario(3, "jefe", Seq("g-miembros"), path = "users", superuser = true),
      4 -> usuario(4, "juan", Seq("g-miembros")),
      5 -> usuario(5, "ana", Seq("g-miembros"), path = "users")
    ))
    val admin = new AuthentikAdmin(falso, "renacer-miembros", "renacer-admin", "renacer-puerta", "renacer")

    Seq(1, 2, 3).foreach { id =>
      val e = intercept[AuthentikError](admin.cambiarPassword(id, "contraseña-larga"))
      assert(e.status == 404, s"usuario $id")
      intercept[AuthentikError](admin.eliminar(id))
      intercept[AuthentikError](admin.definirAdmin(id, valor = true))
    }
    assert(falso.escrituras.isEmpty, falso.escrituras)

    admin.cambiarPassword(4, "contraseña-larga")
    admin.cambiarPassword(5, "contraseña-larga")
    assert(falso.escrituras == Seq("POST /core/users/4/set_password/", "POST /core/users/5/set_password/"))
  }

  test("rechaza contraseñas cortas antes de llamar a Authentik") {
    val falso = new AuthentikFalso(Map(4 -> usuario(4, "juan", Seq("g-miembros"))))
    val admin = new AuthentikAdmin(falso, "renacer-miembros", "renacer-admin", "renacer-puerta", "renacer")
    assert(intercept[AuthentikError](admin.cambiarPassword(4, "corta")).status == 400)
    assert(falso.escrituras.isEmpty)
  }
}
