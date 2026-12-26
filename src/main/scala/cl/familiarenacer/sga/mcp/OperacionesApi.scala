package cl.familiarenacer.sga.mcp

import cl.familiarenacer.sga.auth.{Autenticacion, Requisito, UsuarioSesion}
import cl.familiarenacer.sga.modelos.TipoAcceso
import play.api.libs.json._

case class OperacionApi(metodo: String, ruta: String, requisito: Requisito, descripcion: String, ejemplo: Option[JsValue]) {
  val area: String = ruta.split('/').filter(_.nonEmpty).drop(1).headOption.getOrElse("")
  /** Para una ruta con ID de evento o campaña basta tener alguno compartido; el ID concreto se revisa al llamar. */
  def permitida(usuario: Option[UsuarioSesion]): Boolean = usuario.forall(u => requisito match {
    case Requisito.Registro(tipo, _) => u.esAdmin || (u.esOperador && u.accesos.registros(tipo).nonEmpty)
    case otro => Autenticacion.autorizar(u, otro).isEmpty
  })
  /** No se pudieron leer los accesos de la persona: no se sabe si puede. */
  def sinComprobar(usuario: Option[UsuarioSesion]): Boolean = requisito.dependeDeAccesos && usuario.exists(!_.accesos.disponibles)
  private def permiso: String = requisito match {
    case Requisito.Publico | Requisito.Operador | Requisito.Compartidos => "miembro"
    case Requisito.Admin => "administrador"
    case Requisito.Seccion(s) => s"administrador o sección $s compartida"
    case Requisito.Registro(tipo, _) => s"administrador o ${if (tipo == TipoAcceso.Evento) "evento compartido" else "campaña compartida"}"
    case Requisito.GrupoPersona(s) => s"administrador, evento o campaña compartidos, o sección ${s.toSeq.sorted.mkString(" o ")} compartida"
  }
  def coincide(metodo: String, ruta: String): Boolean = this.metodo == metodo.toUpperCase && OperacionesApi.calza(this.ruta, ruta)
  def json(usuario: Option[UsuarioSesion]): JsObject = Json.obj(
    "metodo" -> metodo, "ruta" -> ruta,
    "permiso" -> permiso,
    "permitida" -> (if (sinComprobar(usuario)) JsNull else JsBoolean(permitida(usuario))), "descripcion" -> descripcion
  ) ++ ejemplo.fold(Json.obj())(e => Json.obj("ejemplo" -> e))
}

/**
 * Catálogo de lo que se puede hacer con la API. Las rutas salen de los endpoints registrados en cask, así que
 * un endpoint nuevo aparece solo en el MCP y en el Dashboard AI; aquí solo se agregan descripciones y ejemplos.
 */
object OperacionesApi {

  /** Fuera del catálogo: el propio MCP, la prueba, el huellero (necesita el lector físico) y descargas para <img>. */
  private val excluidas = Seq(
    "^/api/personas/test$", "^/api/huellero(/.*)?$", "^/api/asistencia/eventos/:eventoId/huella$", "^/api/personas/:id/huellas(/.*)?$"
  ).map(_.r)

  def desde(rutas: Seq[cask.Routes]): List[OperacionApi] = {
    val registradas = for {
      r <- rutas
      m <- r.caskMetadata.value
      metodo <- m.endpoint.methods.map(_.toUpperCase) if metodo != "OPTIONS"
      ruta = m.endpoint.path if ruta.startsWith("/api/") && !excluidas.exists(_.matches(ruta))
    } yield (metodo, ruta)
    registradas.distinct.sortBy { case (metodo, ruta) => (ruta, orden(metodo)) }.map { case (metodo, ruta) =>
      val (descripcion, ejemplo) = documentacion.getOrElse(s"$metodo $ruta", (descripcionGenerica(metodo, ruta), None))
      OperacionApi(metodo, ruta, Autenticacion.requisito(metodo, ejemploRuta(ruta)), descripcion, ejemplo)
    }.toList
  }

  /** ¿La ruta concreta /api/personas/12 corresponde al patrón /api/personas/:id? */
  def calza(patron: String, ruta: String): Boolean = {
    val p = patron.split('/').filter(_.nonEmpty)
    val r = ruta.split('/').filter(_.nonEmpty)
    p.length == r.length && p.zip(r).forall { case (a, b) => a.startsWith(":") || a == b }
  }

  private def ejemploRuta(ruta: String) = ruta.split('/').map(s => if (s.startsWith(":")) "1" else s).mkString("/")
  private def orden(metodo: String) = Seq("GET", "POST", "PUT", "PATCH", "DELETE").indexOf(metodo)

  private def descripcionGenerica(metodo: String, ruta: String): String = metodo match {
    case "GET" => s"Consulta ${ruta.stripPrefix("/api/")}."
    case "POST" => s"Crea o ejecuta ${ruta.stripPrefix("/api/")}."
    case "PUT" | "PATCH" => s"Modifica ${ruta.stripPrefix("/api/")}."
    case _ => s"Elimina ${ruta.stripPrefix("/api/")}."
  }

  private def d(descripcion: String, ejemplo: JsValue = JsNull): (String, Option[JsValue]) = (descripcion, Option(ejemplo).filter(_ != JsNull))

  private val persona = Json.obj("nombres" -> "Ana", "apellidos" -> "Pérez Soto", "rut" -> "12.345.678-5", "telefono" -> "+56912345678",
    "correo" -> "ana@correo.cl", "direccion" -> "Calle 123", "comuna" -> "Puente Alto", "region" -> "Metropolitana",
    "genero" -> "Femenino", "fechaNacimiento" -> "2015-04-20", "ocupacion" -> "Estudiante", "sector" -> "", "anotaciones" -> "", "gestorId" -> 3)
  private val institucion = Json.obj("razonSocial" -> "Comercial Ejemplo SpA", "rut" -> "76.123.456-7", "nombreFantasia" -> "Ejemplo",
    "subtipoInstitucion" -> "Empresa", "rubro" -> "Alimentos", "telefono" -> "", "correo" -> "", "direccion" -> "", "comuna" -> "")
  private val ingreso = Json.obj("origenEntidadId" -> 10, "responsableInternoId" -> 3, "fecha" -> "2026-11-30", "estado" -> "Cerrado", "anotaciones" -> "")

  val documentacion: Map[String, (String, Option[JsValue])] = Map(
    // Personas e instituciones
    "GET /api/entidades" -> d("Busca personas e instituciones. Query: q (nombre, RUT o comuna, sin distinguir acentos) y tipo (PersonaNatural o Institucion). Úsala para obtener IDs."),
    "GET /api/entidades/existe-rut" -> d("¿Ya existe ese RUT? Query: rut."),
    "POST /api/entidades/actualizar" -> d("Actualiza una persona (formato antiguo). Prefiere PUT /api/personas/:id."),
    "GET /api/personas" -> d("Lista todas las personas con su ficha (sin la sección Entidades, solo nombre y RUT, más correo y foto en la propia). Es grande: usa buscar, campos y limite."),
    "GET /api/personas/:id" -> d("Ficha completa de una persona, con sus etiquetas."),
    "POST /api/personas" -> d("Registra una persona con ficha completa. Solo nombres es obligatorio. Admite foto (archivo en el campo foto, máx. 5 MB).", persona),
    "POST /api/personas/rapida" -> d("Alta mínima de una persona (miembros y administradores): nombres, apellidos y teléfono.",
      Json.obj("nombres" -> "Ana", "apellidos" -> "Pérez", "telefono" -> "+56912345678")),
    "PUT /api/personas/:id" -> d("Modifica la ficha de una persona. Con fusionar basta enviar los campos que cambian.", Json.obj("telefono" -> "+56987654321")),
    "DELETE /api/personas/:id" -> d("Elimina una persona."),
    "GET /api/personas/:id/foto" -> d("Descarga la foto de la persona (imagen)."),
    "POST /api/personas/:id/foto" -> d("Sube o reemplaza la foto de una persona: archivo en el campo foto (JPG, PNG o WebP, máx. 5 MB)."),
    "DELETE /api/personas/:id/foto" -> d("Quita la foto de una persona (la ficha queda sin foto). Pide confirmación antes."),
    "GET /api/instituciones" -> d("Lista las instituciones."),
    "GET /api/instituciones/:id" -> d("Ficha de una institución."),
    "POST /api/instituciones" -> d("Registra una institución. razonSocial es obligatoria.", institucion),
    "PUT /api/instituciones/:id" -> d("Modifica una institución. Con fusionar basta enviar los campos que cambian.", Json.obj("rubro" -> "Construcción")),
    "DELETE /api/instituciones/:id" -> d("Elimina una institución."),
    "GET /api/beneficiarios" -> d("Personas con rol de beneficiario."),
    "GET /api/colaboradores" -> d("Personas con rol de colaborador (donantes, padrinos)."),
    "GET /api/trabajadores" -> d("Personas con rol de trabajador."),
    "GET /api/directivos" -> d("Personas con rol de directivo."),
    "GET /api/personas/:id/apoderados" -> d("Apoderados de una persona (por ejemplo, de un niño)."),
    "GET /api/personas/:id/personas-a-cargo" -> d("Personas a cargo de un apoderado."),
    "PUT /api/personas/:id/apoderados/:apoderadoId" -> d("Vincula (o actualiza) al apoderado de una persona.",
      Json.obj("parentesco" -> "Madre", "esContactoPrincipal" -> true, "observaciones" -> "")),
    "DELETE /api/personas/:id/apoderados/:apoderadoId" -> d("Quita el vínculo de apoderado."),

    // Etiquetas
    "GET /api/etiquetas" -> d("Lista las etiquetas."),
    "POST /api/etiquetas" -> d("Crea una etiqueta.", Json.obj("nombre" -> "Voluntario", "descripcion" -> "", "color" -> "#3b82f6")),
    "PUT /api/etiquetas/:id" -> d("Modifica una etiqueta (envía el objeto completo).", Json.obj("nombre" -> "Voluntario", "descripcion" -> "", "color" -> "#3b82f6", "activa" -> true)),
    "DELETE /api/etiquetas/:id" -> d("Elimina una etiqueta y la quita de todas las personas."),
    "GET /api/entidades/:id/etiquetas" -> d("Etiquetas de una persona o institución."),
    "POST /api/entidades/:id/etiquetas/:etiquetaId" -> d("Asigna una etiqueta a una persona o institución."),
    "DELETE /api/entidades/:id/etiquetas/:etiquetaId" -> d("Quita una etiqueta a una persona o institución."),
    "POST /api/etiquetas/:etiquetaId/entidades" -> d("Asigna una etiqueta a varias personas.", Json.obj("entidadIds" -> Json.arr(10, 11))),
    "DELETE /api/etiquetas/:etiquetaId/entidades" -> d("Quita una etiqueta a varias personas.", Json.obj("entidadIds" -> Json.arr(10, 11))),

    // Familias
    "GET /api/personas/:id/familias" -> d("Familias a las que pertenece una persona, con todos sus integrantes."),
    "GET /api/familias" -> d("Lista los grupos familiares."),
    "GET /api/familias/:id" -> d("Un grupo familiar."),
    "POST /api/familias" -> d("Crea un grupo familiar.", Json.obj("nombreFamilia" -> "Familia Pérez", "jefeHogarId" -> 10, "puntosVulnerabilidad" -> 0, "justificacionVulnerabilidad" -> "")),
    "PUT /api/familias/:id" -> d("Modifica un grupo familiar. Con fusionar basta enviar los campos que cambian.", Json.obj("puntosVulnerabilidad" -> 5)),
    "DELETE /api/familias/:id" -> d("Elimina un grupo familiar."),
    "GET /api/familias/:id/beneficiarios" -> d("Integrantes de una familia."),
    "POST /api/familias/:id/beneficiarios" -> d("Agrega un integrante a la familia.", Json.obj("personaId" -> 12, "rolFamiliar" -> "Hijo/a", "observaciones" -> "")),
    "PUT /api/familias/:id/beneficiarios/:personaId" -> d("Cambia el rol de un integrante.", Json.obj("personaId" -> 12, "rolFamiliar" -> "Hijo/a", "observaciones" -> "")),
    "DELETE /api/familias/:id/beneficiarios/:personaId" -> d("Quita a una persona de la familia (la persona sigue registrada)."),
    "GET /api/familias/:id/miembros" -> d("Igual que /beneficiarios."),
    "POST /api/familias/:id/miembros" -> d("Igual que /beneficiarios."),
    "PUT /api/familias/:id/miembros/:personaId" -> d("Igual que /beneficiarios."),
    "DELETE /api/familias/:id/miembros/:personaId" -> d("Igual que /beneficiarios."),

    // Asistencia
    "GET /api/asistencia/eventos" -> d("Lista los eventos de asistencia que tu cuenta puede ver."),
    "POST /api/asistencia/eventos" -> d("Crea un evento (solo administradores).", Json.obj("nombre" -> "Once Navideña", "fecha" -> "2026-12-20", "descripcion" -> "")),
    "GET /api/asistencia/eventos/:eventoId" -> d("Detalle de un evento: columnas y asistentes (con el id de asistencia de cada uno)."),
    "DELETE /api/asistencia/eventos/:eventoId" -> d("Elimina un evento con toda su asistencia."),
    "POST /api/asistencia/eventos/:eventoId/personas" -> d("Registra la asistencia de una persona.", Json.obj("personaId" -> 12)),
    "DELETE /api/asistencia/eventos/:eventoId/personas/:asistenciaId" -> d("Quita una asistencia (usa el id de asistencia, no el de la persona)."),
    "POST /api/asistencia/eventos/:eventoId/columnas" -> d("Agrega una columna: boolean, text o number.", Json.obj("nombre" -> "Recibió colación", "tipo" -> "boolean")),
    "DELETE /api/asistencia/eventos/:eventoId/columnas/:columnaId" -> d("Elimina una columna y sus valores."),
    "PUT /api/asistencia/eventos/:eventoId/valores-lote" -> d("Guarda varias celdas de una columna de una vez (1 a 2000, sin repetir): todas o ninguna. version es la actual de cada celda (0 si está vacía). Si alguna no se puede, responde 409 con conflictos: motivo cambio (otra persona la modificó) o no_existe. Pide confirmación antes.",
      Json.obj("columnaId" -> 4, "celdas" -> Json.arr(Json.obj("asistenciaId" -> 31, "valor" -> true, "version" -> 0), Json.obj("asistenciaId" -> 32, "valor" -> true, "version" -> 2)))),
    "PUT /api/asistencia/eventos/:eventoId/personas/:asistenciaId/valores/:columnaId" -> d("Guarda una celda. version es la actual de la celda (0 si está vacía).",
      Json.obj("valor" -> true, "version" -> 0)),

    // Campañas
    "GET /api/campanas" -> d("Lista las campañas que tu cuenta puede ver."),
    "POST /api/campanas" -> d("Crea una campaña (solo administradores). plantilla: apadrinamiento o personalizada.", Json.obj("nombre" -> "Navidad 2026", "fecha" -> "2026-12-24", "descripcion" -> "", "plantilla" -> "apadrinamiento")),
    "GET /api/campanas/:id" -> d("Detalle de una campaña con IDs y versiones de columnas, participantes y celdas. Consúltalo antes de editar."),
    "PUT /api/campanas/:id/estado" -> d("Cambia el estado (borrador, activa, cerrada) con la versión actual de la campaña.", Json.obj("estado" -> "activa", "version" -> 1)),
    "PUT /api/campanas/:id/usa-padrinos" -> d("Muestra u oculta al padrino / madrina en la campaña con su versión actual. Ocultarlo no borra las asignaciones.", Json.obj("usaPadrinos" -> false, "version" -> 1)),
    "POST /api/campanas/:id/participantes" -> d("Agrega a un beneficiario.", Json.obj("beneficiarioId" -> 12)),
    "PUT /api/campanas/:id/participantes/:participanteId/padrino" -> d("Asigna o reemplaza el padrino principal (o null para quitarlo) con la versión del participante. Para un segundo padrino usa POST .../padrinos.", Json.obj("padrinoId" -> 20, "version" -> 1)),
    "POST /api/campanas/:id/participantes/:participanteId/padrinos" -> d("Agrega otro padrino o madrina al participante (p. ej. un segundo padrino) con la versión del participante. Si no tenía, queda como principal.", Json.obj("padrinoId" -> 21, "version" -> 2)),
    "DELETE /api/campanas/:id/participantes/:participanteId/padrinos/:padrinoId" -> d("Quita a uno de los padrinos del participante. Query: version (del participante). Si era el principal, el siguiente pasa a principal."),
    "DELETE /api/campanas/:id/participantes/:participanteId" -> d("Retira a un participante y borra su seguimiento."),
    "POST /api/campanas/:id/columnas" -> d("Agrega una columna: boolean, text, number, ficha (con campo), whatsapp, select (con opciones) o rating.",
      Json.obj("nombre" -> "Talla", "tipo" -> "select", "opciones" -> Json.arr(Json.obj("id" -> "s", "nombre" -> "S"), Json.obj("id" -> "m", "nombre" -> "M")))),
    "PUT /api/campanas/:id/orden-columnas" -> d("Reordena las columnas: todos los IDs una vez.", Json.obj("columnas" -> Json.arr(3, 1, 2))),
    "DELETE /api/campanas/:id/columnas/:columnaId" -> d("Elimina una columna y todos sus valores."),
    "PUT /api/campanas/:id/columnas/:columnaId/opciones" -> d("Reemplaza las opciones de una columna select. Conserva los IDs para no perder asignaciones.",
      Json.obj("opciones" -> Json.arr(Json.obj("id" -> "s", "nombre" -> "S")), "version" -> 1)),
    "PUT /api/campanas/:id/columnas/:columnaId/mensaje" -> d("Edita la plantilla de WhatsApp (destinatario beneficiario o colaborador).",
      Json.obj("mensaje" -> "Hola {nombre}", "destinatario" -> "colaborador", "version" -> 1)),
    "PUT /api/campanas/:id/columnas/:columnaId/por-padrino" -> d("Activa (o desactiva) que una columna boolean, text, number, select o rating guarde un valor distinto para cada padrino. Al desactivarla se conservan solo los del principal.",
      Json.obj("porPadrino" -> true, "version" -> 1)),
    "PUT /api/campanas/:id/valores-lote" -> d("Guarda varias celdas de una columna boolean, text, number, select o rating de una vez (1 a 2000, sin repetir): todas o ninguna. columnaVersion es la de la columna y version la de cada celda (0 si está vacía). En columnas porPadrino envía padrinoId si el participante tiene padrino, también para el principal; en las demás no lo envíes. Si alguna no se puede, responde 409 con conflictos: motivo cambio, no_existe, sin_padrino o padrino_no_existe. Pide confirmación antes.",
      Json.obj("columnaId" -> 7, "columnaVersion" -> 1, "celdas" -> Json.arr(Json.obj("participanteId" -> 31, "valor" -> true, "version" -> 0), Json.obj("participanteId" -> 32, "valor" -> true, "version" -> 2)))),
    "PUT /api/campanas/:id/participantes/:participanteId/valores/:columnaId" -> d("Guarda una celda. version de la celda (0 si está vacía); columnaVersion para select o whatsapp. En columnas porPadrino, padrinoId indica de qué padrino adicional es el valor (sus versiones están en valoresPadrinos).",
      Json.obj("valor" -> true, "version" -> 0)),

    // Tareas
    "GET /api/tareas" -> d("Lista las tareas que creaste, las que tienes a cargo y las demás en que tienes acceso a todos sus registros. Cada una trae vinculos (tipo, id, nombre, ruta, disponible, puedeQuitar); nombre y ruta son null si no tienes acceso al registro o ya no existe. vinculo es el primero. Query: estado (pendiente = por hacer, en_curso, lista_para_verificar, cerrada; varios separados por coma), prioridad (sin_prioridad, baja, media, alta, urgente; varias separadas por coma), orden (reciente, o posicion = el del tablero), mias, q (descripción o ID), responsable (nombre), vinculoTipo y vinculoId juntos (tareas de ese registro), editables=true (abiertas que puedes editar), limite y offset."),
    "GET /api/tareas/:id" -> d("Detalle, transiciones disponibles, versión, registros vinculados, historial y tiempos registrados de una tarea. En el historial, vinculos trae los registros de cada cambio y vinculosOcultos cuántos se omiten: los que ya no están en la tarea y no puedes ver o no existen."),
    "GET /api/tareas/:id/destino" -> d("Resuelve el primer registro vinculado a la tarea si existe y tienes acceso. Los demás están en vinculos del detalle."),
    "GET /api/tareas/tipos" -> d("Tipos de registros que puedes vincular a una tarea."),
    "GET /api/tareas/destinos" -> d("Busca registros para vincular, solo entre los que tienes acceso. Query: tipo (de /api/tareas/tipos), q (nombre o ID)."),
    "GET /api/tareas/responsables" -> d("Miembros activos a los que puedes asignar tareas. Si es para ti, usa responsableId null."),
    "POST /api/tareas" -> d("Crea una tarea por hacer (estado pendiente en la API), arriba de su columna. prioridad (sin_prioridad, baja, media, alta, urgente) y fechaLimite (AAAA-MM-DD) son opcionales. responsableId null = para ti, o sin nadie si envías sinResponsable true; vinculos son los registros de la tarea (hasta 200; vacío = tarea general) y se guardan todos o ninguno. Describe la acción sin copiar datos personales; se corrigen en su ficha.",
      Json.obj("descripcion" -> "Verificar la entrega", "responsableId" -> JsNull,
        "vinculos" -> Json.arr(Json.obj("tipo" -> "campana", "id" -> 3), Json.obj("tipo" -> "ingreso", "id" -> 25)),
        "prioridad" -> "media", "fechaLimite" -> "2026-08-15")),
    "PUT /api/tareas/:id" -> d("Edita la descripción, la prioridad y la fecha límite (null = sin fecha) de una tarea abierta, con su versión actual. Solo su responsable, quien la creó o administración.",
      Json.obj("descripcion" -> "Verificar la entrega", "prioridad" -> "alta", "fechaLimite" -> "2026-08-15", "version" -> 1)),
    "PUT /api/tareas/:id/responsable" -> d("Reasigna una tarea abierta con su versión actual (responsableId null = para ti; con sinResponsable true queda sin nadie). Solo su responsable, quien la creó o administración.",
      Json.obj("responsableId" -> 12, "version" -> 1)),
    "POST /api/tareas/:id/vinculos" -> d("Adjunta de 1 a 200 registros a una tarea abierta que puedes editar, todos o ninguno. Debes tener acceso a cada uno; los que ya tenía se ignoran. Quien no tenga acceso a todos los registros deja de ver la tarea, salvo quien la creó, su responsable y administración. El responsable debe poder ver los que se agregan. No usa version.",
      Json.obj("vinculos" -> Json.arr(Json.obj("tipo" -> "campana", "id" -> 3), Json.obj("tipo" -> "ingreso", "id" -> 25)))),
    "DELETE /api/tareas/:id/vinculos/:tipo/:vinculoId" -> d("Quita un registro de una tarea abierta que puedes editar; el registro no se borra. Solo quien tiene acceso a ese registro o administración, porque puede dejar la tarea a la vista de más personas. Sin cuerpo."),
    "DELETE /api/tareas/:id" -> d("Elimina para siempre una tarea, su historial y sus tiempos, esté abierta o cerrada. Solo administración."),
    "PUT /api/tareas/:id/estado" -> d("Cambia al estado indicado con la versión actual y deja la tarea arriba de su columna. Usa una transición de estadosDisponibles en el detalle; por hacer es pendiente. Cerrarla detiene sus temporizadores.",
      Json.obj("estado" -> "lista_para_verificar", "version" -> 1)),
    "PUT /api/tareas/:id/mover" -> d("Mueve una tarea abierta en el tablero, dentro de su columna o a otro estado permitido. Indica antesDe o despuesDe con el ID de una tarea de la columna de destino; sin ninguno queda arriba. El orden es el mismo para todos.",
      Json.obj("estado" -> "en_curso", "version" -> 1, "antesDe" -> 15, "despuesDe" -> JsNull)),
    "POST /api/tareas/:id/temporizador/iniciar" -> d("Inicia tu temporizador en una tarea abierta que creaste, tienes asignada o administras. Detiene el que tengas en otra tarea. Sin cuerpo."),
    "POST /api/tareas/:id/temporizador/detener" -> d("Detiene tu temporizador en la tarea, si está corriendo. Sin cuerpo."),

    // Inventario
    "GET /api/catalogo" -> d("Ítems del catálogo con stock y precios."),
    "POST /api/catalogo" -> d("Crea un ítem del catálogo.", Json.obj("nombre" -> "Arroz 1 kg", "categoria" -> "Alimentos", "unidadMedidaEstandar" -> "unidad", "precioReferencia" -> 1290)),
    "PUT /api/catalogo/:id" -> d("Modifica un ítem del catálogo (incluye el id en el cuerpo).", Json.obj("id" -> 5, "nombre" -> "Arroz 1 kg", "categoria" -> "Alimentos", "unidadMedidaEstandar" -> "unidad", "precioReferencia" -> 1390)),
    "GET /api/catalogo/codigo/:codigo" -> d("Busca un producto por código de barras."),
    "GET /api/catalogo/buscar" -> d("Busca ítems del catálogo. Query: q."),
    "GET /api/catalogo/utilitarios" -> d("Categorías y unidades usadas en el catálogo."),
    "GET /api/catalogo/utilitarios/categorias" -> d("Categorías usadas en el catálogo."),

    // Cuentas
    "GET /api/cuentas" -> d("Cuentas y fondos con su saldo (saldoActual es null sin la sección Cuentas)."),
    "GET /api/cuentas/:id" -> d("Una cuenta con su saldo."),
    "POST /api/cuentas" -> d("Crea una cuenta.", Json.obj("nombre" -> "Fondo Navidad")),
    "PUT /api/cuentas/:id" -> d("Renombra una cuenta.", Json.obj("nombre" -> "Fondo Navidad 2026")),
    "DELETE /api/cuentas/:id" -> d("Elimina una cuenta."),
    "GET /api/cuentas/:id/movimientos" -> d("Movimientos de una cuenta."),

    // Ingresos
    "GET /api/ingresos" -> d("Historial de ingresos (donaciones, compras, subvenciones, ajustes)."),
    "GET /api/ingresos/:id" -> d("Detalle de un ingreso."),
    "PUT /api/ingresos/:id" -> d("Modifica un ingreso. Con fusionar basta enviar lo que cambia (por ejemplo ingreso.anotaciones).", Json.obj("ingreso" -> Json.obj("anotaciones" -> "Corregido"))),
    "POST /api/ingresos/:id/anular" -> d("Anula un ingreso y revierte su efecto en stock o saldos."),
    "POST /api/ingresos/donacion" -> d("Registra una donación en dinero.", Json.obj(
      "ingreso" -> (ingreso ++ Json.obj("montoTotal" -> 50000, "tipoTransaccion" -> "Donacion")),
      "donacion" -> Json.obj("propositoEspecifico" -> "Navidad", "gestorId" -> 3),
      "pecuniario" -> Json.obj("cuentaDestinoId" -> 1, "metodoTransferencia" -> "Transferencia"))),
    "POST /api/ingresos/donacion-bienes" -> d("Registra una donación en especie. Cada ítem con itemCatalogoId, o nombre/categoria/unidad para crear uno nuevo.", Json.obj(
      "ingreso" -> (ingreso ++ Json.obj("montoTotal" -> 12900, "tipoTransaccion" -> "Donacion")),
      "donacion" -> Json.obj("propositoEspecifico" -> ""),
      "items" -> Json.arr(Json.obj("itemCatalogoId" -> 5, "nombre" -> "Arroz 1 kg", "categoria" -> "Alimentos", "unidad" -> "unidad", "cantidad" -> 10, "precio" -> 1290)))),
    "POST /api/ingresos/compra" -> d("Registra una compra. El neto + IVA debe cuadrar con los ítems.", Json.obj(
      "ingreso" -> (ingreso ++ Json.obj("montoTotal" -> 11900, "tipoTransaccion" -> "Compra")),
      "compra" -> Json.obj("cuentaOrigenId" -> 1, "numeroFacturaBoleta" -> "B-1234", "montoNeto" -> 10000, "montoIva" -> 1900),
      "detalles" -> Json.arr(Json.obj("itemCatalogoId" -> 5, "cantidad" -> 10, "precioUnitarioIngreso" -> 1190)))),
    "POST /api/ingresos/compra/boleta" -> d("Adjunta la boleta o factura de una compra: archivo en el campo boleta y cuerpo con boletaCompraId (el id del ingreso).",
      Json.obj("boletaCompraId" -> 25)),
    "GET /api/ingresos/compras" -> d("Compras registradas, con si tienen boleta."),
    "GET /api/ingresos/compra/boleta/:ingresoId" -> d("Datos de la boleta de una compra."),
    "GET /api/ingresos/compra/boleta/:ingresoId/download" -> d("Descarga la boleta de una compra."),
    "POST /api/ingresos/subvencion" -> d("Registra una subvención.", Json.obj(
      "ingreso" -> (ingreso ++ Json.obj("montoTotal" -> 1000000, "tipoTransaccion" -> "Subvencion")),
      "subvencion" -> Json.obj("nombreProyecto" -> "Proyecto X", "fechaRendicionLimite" -> "2027-03-31"),
      "pecuniario" -> Json.obj("cuentaDestinoId" -> 1, "metodoTransferencia" -> "Transferencia"))),
    "POST /api/ingresos/ajuste" -> d("Ajuste de entrada (sobran bienes o dinero). El de salida es un egreso tipo Ajuste.", Json.obj(
      "ingreso" -> Json.obj("responsableInternoId" -> 3, "fecha" -> "2026-11-30", "anotaciones" -> "Conteo físico"),
      "items" -> Json.arr(Json.obj("itemCatalogoId" -> 5, "cantidad" -> 2)))),

    // Egresos
    "GET /api/egresos" -> d("Egresos. Query opcional: tipo_egreso, destino_entidad_id."),
    "GET /api/egresos/:id" -> d("Detalle de un egreso."),
    "POST /api/egresos" -> d("Registra un egreso: Ayuda Social, Consumo Interno o Ajuste. Con ítems (detalles) o en dinero (pecuniario).", Json.obj(
      "egreso" -> Json.obj("fecha" -> "2026-11-30", "tipoEgreso" -> "Ayuda Social", "destinoEntidadId" -> 12, "responsableInternoId" -> 3, "montoTotal" -> 12900, "propositoEspecifico" -> "Canasta"),
      "detalles" -> Json.arr(Json.obj("itemCatalogoId" -> 5, "cantidad" -> 10, "precioUnitarioPpp" -> 1290)))),
    "PUT /api/egresos/:id" -> d("Modifica un egreso. Con fusionar basta enviar lo que cambia.", Json.obj("egreso" -> Json.obj("anotaciones" -> "Corregido"))),
    "DELETE /api/egresos/:id" -> d("Elimina definitivamente un egreso. Prefiere anular."),
    "POST /api/egresos/:id/anular" -> d("Anula un egreso y revierte su efecto en stock o saldos."),

    // Solicitudes
    "GET /api/solicitudes" -> d("Solicitudes de materiales."),
    "GET /api/solicitudes/:id" -> d("Detalle de una solicitud."),
    "POST /api/solicitudes" -> d("Crea una solicitud de materiales.", Json.obj(
      "solicitud" -> Json.obj("id" -> 0, "solicitanteId" -> 3, "programa" -> "Reforzamiento", "estado" -> "Pendiente"),
      "items" -> Json.arr(Json.obj("id" -> 0, "itemCatalogoId" -> 5, "descripcionManual" -> JsNull, "cantidadRequerida" -> 2)))),
    "POST /api/solicitudes/:id/entregar" -> d("Entrega una solicitud (genera el egreso).", Json.obj(
      "fecha" -> "2026-11-30", "responsableInternoId" -> 3, "items" -> Json.arr(Json.obj("itemCatalogoId" -> 5, "cantidad" -> 2)))),
    "POST /api/solicitudes/:id/cancelar" -> d("Cancela una solicitud."),

    // Ubicaciones
    "GET /api/ubicaciones/regiones" -> d("Regiones de Chile."),
    "GET /api/ubicaciones/comunas" -> d("Comunas. Query opcional: regionId."),

    // Accesos compartidos
    "GET /api/accesos/mios" -> d("Lo que tienes compartido y vigente: secciones, eventos y campañas."),
    "GET /api/accesos/usuarios" -> d("Miembros activos con los que se puede compartir."),
    "GET /api/accesos" -> d("Con quién está compartido un registro o sección. Query: tipo (evento_asistencia, campana, entidades, familias, catalogo o cuentas) y recursoId (solo evento_asistencia y campana)."),
    "POST /api/accesos" -> d("Comparte un evento, una campaña o una sección completa con un miembro. Dentro de lo compartido puede lo mismo que un administrador, incluso borrar. venceEn null = hasta que se quite. Si ya lo tenía, cambia el vencimiento.",
      Json.obj("tipo" -> "campana", "recursoId" -> 3, "usuarioId" -> 12, "venceEn" -> "2026-12-31T23:59:00Z")),
    "DELETE /api/accesos/:id" -> d("Quita un acceso compartido. Se corta de inmediato."),

    // Usuarios (Authentik)
    "GET /api/usuarios" -> d("Usuarios del SGA en Authentik."),
    "GET /api/usuarios/existe" -> d("¿Existe ese nombre de usuario? Query: username."),
    "GET /api/usuarios/auditoria" -> d("Registro de cambios de usuarios. Query opcional: limite."),
    "POST /api/usuarios" -> d("Crea un usuario.", Json.obj("name" -> "Ana Pérez", "email" -> "ana@correo.cl", "isAdmin" -> false)),
    "PATCH /api/usuarios/:id" -> d("Modifica nombre, correo o si está activo.", Json.obj("isActive" -> false)),
    "POST /api/usuarios/:id/password" -> d("Cambia la contraseña de un usuario.", Json.obj("password" -> "una-contraseña-segura")),
    "POST /api/usuarios/:id/admin" -> d("Da o quita el rol de administrador.", Json.obj("valor" -> true)),
    "POST /api/usuarios/:id/puerta" -> d("Da o quita el acceso de administración de la puerta.", Json.obj("valor" -> true)),
    "DELETE /api/usuarios/:id" -> d("Elimina un usuario.")
  )
}
