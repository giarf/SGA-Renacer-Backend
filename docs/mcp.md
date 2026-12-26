# Servidor MCP del SGA

El backend publica un servidor [MCP](https://modelcontextprotocol.io) con **toda la API del SGA**, para operarla desde
un asistente (Claude, ChatGPT, Cursor, OpenCode…) y desde el **Dashboard AI** de la web, que usa este mismo servidor.

## MCP y API: no se duplica nada

Las herramientas del MCP no tienen lógica de negocio propia: **llaman a la API por HTTP local reenviando el token del
usuario** (`mcp/ClienteApi.scala`). Cada llamada pasa por el mismo filtro de autenticación, los mismos permisos
(miembro, administrador o acceso compartido, ver `Autenticacion.requisito`) y las mismas validaciones que la web.
Los atajos de campañas leen el repositorio directamente y revisan ellos mismos qué campañas puede ver quien llama.
Si no se pudieron leer los accesos compartidos, las herramientas responden `503: …` (reintentar), `quien_soy` trae un `aviso` y
`listar_operaciones` marca `permitida: null` en lo que quedó sin comprobar.

El catálogo de operaciones (`mcp/OperacionesApi.scala`) se arma solo con los endpoints registrados en cask. **Un endpoint
nuevo aparece automáticamente** en el MCP y en el Dashboard AI con su permiso correcto; opcionalmente se le agrega una
descripción y un cuerpo de ejemplo en `OperacionesApi.documentacion` para que el asistente lo use mejor.

Quedan fuera del catálogo el huellero (necesita el lector físico) y `/api/personas/test`.

- **URL:** `https://<host del API>/mcp` (p. ej. `https://api.familiarenacer.cl/mcp`)
- **Transporte:** Streamable HTTP, protocolo `2025-06-18` (acepta también `2025-03-26` y `2024-11-05`).
  Solo `POST` con respuestas `application/json`; no hay SSE (`GET /mcp` responde 405).
- **Acceso:** el token de Authentik del usuario, igual que la web. Exige grupo `renacer-miembros` o `renacer-admin`.

## Conectar un cliente

Basta con la URL del servidor: `https://api.familiarenacer.cl/mcp`. No hace falta escribir client_id
(sirve igual para el conector de Orca, OpenCode, Claude Code y cualquier cliente MCP con OAuth).

Cómo se descubre todo:

1. `POST /mcp` sin token responde `401` con
   `WWW-Authenticate: Bearer resource_metadata="https://api.familiarenacer.cl/.well-known/oauth-protected-resource/mcp"`.
2. Ese documento (RFC 9728) dice que el servidor de autorización es `https://api.familiarenacer.cl`.
3. `GET /.well-known/oauth-authorization-server` (también `/.well-known/openid-configuration`) devuelve los
   endpoints de **Authentik** (`authorize`, `token`, `jwks`, `revoke`, `userinfo`), leídos de su
   `openid-configuration` y guardados en caché 30 minutos, más `registration_endpoint` = `/oauth/register`.
4. `POST /oauth/register` (RFC 7591) es un registro **falso**: no guarda nada y siempre responde `201` con
   `client_id` = `sga-renacer-frontend` (el cliente público de la web, sin secreto, PKCE S256). Solo acepta
   `redirect_uris` loopback (`http://127.0.0.1:<puerto>/...` o `http://localhost:<puerto>/...`); otras dan
   `400 invalid_redirect_uri`.
5. El cliente abre el login de Authentik, recibe el código en su redirect local y lo canjea en el token
   endpoint de Authentik. El backend valida el token igual que el de la web.

Sobre `issuer`: los metadatos dicen `issuer` = `https://api.familiarenacer.cl` (la base del backend), no el
de Authentik, porque el SDK de MCP (el que usa OpenCode 2.x) exige que coincida con la URL de
`authorization_servers`. No rompe el flujo porque Authentik no envía `iss` en la redirección de vuelta y el
canje del código no lo revisa. El emisor real queda informativo en `authentik_issuer`; el backend sigue
validando que los tokens vengan de `AUTHENTIK_ISSUER`.

**Una vez, en Authentik** (proveedor `sga-renacer`):

- En *Redirect URIs* agregar una entrada **regex**: `http://(127\.0\.0\.1|localhost):\d+/.*`. Los clientes
  eligen puerto y ruta (OpenCode usa `http://127.0.0.1:19876/mcp/oauth/callback`, otros `/callback`).
- Verificar que el scope `offline_access` esté en el proveedor, para que el cliente reciba refresh token.

Si un cliente sí permite escribir client_id, también funciona con `sga-renacer-frontend` y la misma redirect.

| Variable | Valor por defecto | Uso |
|----------|-------------------|-----|
| `MCP_PUBLIC_URL` | `https://api.familiarenacer.cl/mcp` | URL pública exacta de `/mcp` que va en `resource` y en `WWW-Authenticate`; su origen es también el `issuer` y la base de `/oauth/register`. En producción no hace falta definirla; sirve para local u otro dominio |

## Herramientas

| Herramienta | Qué hace |
|-------------|----------|
| `quien_soy` | Usuario que inició sesión, su rol (miembro o administrador) y lo que tiene compartido |
| `listar_operaciones` | Operaciones de la API (`texto?`, `area?`, `metodo?`, `solo_permitidas?`, `detalle?`): método, ruta, descripción, permiso, si tu cuenta puede usarla y un cuerpo de ejemplo |
| `consultar_api` | `GET` a una ruta (`ruta`, `query?`). Los listados se filtran y paginan en el servidor: `buscar` (texto en cualquier campo, sin acentos), `campos`, `limite` (50, máx. 500), `offset` |
| `modificar_api` | `POST`, `PUT`, `PATCH` o `DELETE` (`metodo`, `ruta`, `cuerpo?`, `query?`, `fusionar?`, `archivo?`) |
| `listar_campanas`, `ver_campana`, `resumen_campana`, `buscar_en_campanas` | Atajos de lectura para campañas (resúmenes y búsquedas que con la API costarían muchas llamadas) |

Detalles de `modificar_api`:

- **Permisos:** antes de llamar se revisa la operación contra el catálogo; si la cuenta no tiene permiso responde
  `403: …` sin tocar la API (que igual lo rechazaría).
- **`fusionar`** (solo `PUT`, por defecto `true`): si la ruta tiene un `GET`, lee el registro actual y le aplica los
  campos enviados (merge profundo). Así basta `{"telefono": "+569…"}` para cambiar un teléfono. Con `false` se envía el
  cuerpo tal cual.
- **`archivo`** (`nombre`, `base64`, `tipo?`, `campo?`): se envía `multipart/form-data` con el `cuerpo` como campos de
  texto. El campo es `boleta` si la ruta termina en `/boleta` y `foto` en otro caso. Máximo 10 MB (la foto de persona
  admite 5 MB). Ejemplos: `POST /api/personas/12/foto`, `POST /api/ingresos/compra/boleta` con `{"boletaCompraId": 25}`.
- **Registros de una tarea:** `POST /api/tareas/12/vinculos` con `{"vinculos": [{"tipo": "campana", "id": 3}]}` adjunta uno o
  varios (todos o ninguno), `DELETE /api/tareas/12/vinculos/campana/3` quita uno, y `consultar_api` a `/api/tareas` con
  `vinculoTipo` y `vinculoId` lista las tareas de un registro.
  En el historial del detalle, `vinculosOcultos` dice cuántos registros se omitieron por falta de acceso o porque ya no existen.
- Los errores de la API vuelven como `isError: true` con el status y el mensaje (`400: El nombre es obligatorio`).
- **Cambios en conjunto:** `PUT /api/campanas/:id/valores-lote` y `PUT /api/asistencia/eventos/:eventoId/valores-lote` guardan
  varias celdas de una columna, todas o ninguna. Si alguna no se puede, el error trae también cuáles y por qué (hasta 500):
  `409: No se guardó ningún cambio… Conflictos (1): [{"participanteId":31,"motivo":"cambio"}]`.

| Variable | Valor por defecto | Uso |
|----------|-------------------|-----|
| `SGA_API_INTERNAL_URL` | `http://127.0.0.1:$SGA_API_PORT` (8080) | Dónde llaman las herramientas a la API |

Las búsquedas no distinguen mayúsculas ni acentos. Los errores de uso (ruta inexistente, campaña inexistente, columna
que no existe) vuelven como resultado con `isError: true`.

## Dashboard AI

La vista **Dashboard AI** (miembros y administradores) usa este servidor desde el navegador: llama a `tools/list` y
`tools/call` en `/mcp` con la sesión del usuario (por eso `/mcp` responde con los headers CORS de la web). El modelo ve
las herramientas de lectura del MCP; los cambios los propone con `proponer_cambios`, el usuario los revisa en una
tarjeta de confirmación y recién entonces se ejecutan con `modificar_api`.

Se pueden adjuntar fotos, PDF, planillas (Excel, ODS, CSV) o texto, con el clip, arrastrando o pegando. Las imágenes
(reducidas a 1600 px) y los PDF se envían al modelo; las planillas se convierten a CSV en el navegador. El archivo
original queda en memoria mientras la página esté abierta, para subirlo al SGA (foto de una persona, boleta de una
compra). Para leer imágenes y PDF hace falta un modelo con visión.

## Probar en local

Sin base de datos, con campañas en memoria y sin autenticación:

```sh
AUTH_MODE=off MCP_PUBLIC_URL=http://localhost:8080/mcp sbt "Test/runMain cl.familiarenacer.sga.McpLocal"
curl -s localhost:8080/mcp -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"resumen_campana","arguments":{"id":1}}}'
```

Con la API completa (`SgaApiServer`, con base de datos), las herramientas genéricas se prueban igual:

```sh
curl -s localhost:8080/mcp -H 'Content-Type: application/json' -H "Authorization: Bearer $TOKEN" \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"consultar_api","arguments":{"ruta":"/api/entidades","query":{"q":"juan"}}}}'
```

Código: `mcp/ServidorMcp.scala` (JSON-RPC, instrucciones, metadatos OAuth), `mcp/AutorizacionMcp.scala` (fachada de
autorización y registro), `mcp/HerramientasApi.scala` (herramientas genéricas), `mcp/OperacionesApi.scala` (catálogo),
`mcp/ClienteApi.scala` (llamada a la API), `mcp/HerramientasCampanas.scala` (atajos de campañas) y
`api/routes/McpRoutes.scala`. Pruebas: `McpSpec` y `McpApiSpec`.
