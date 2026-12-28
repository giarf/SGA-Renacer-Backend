# SGA Renacer — Backend API

> Sistema de Gestión Administrativa para Fundación Familia Renacer.  
> API REST construida con **Cask** + **Quill** (Scala 2.13) sobre PostgreSQL.

---

## 🚀 Quick Start

### Prerrequisitos

| Herramienta | Versión mínima |
|-------------|---------------|
| Java (JDK)  | 11+           |
| Scala       | 2.13.x        |
| SBT         | 1.8+          |
| PostgreSQL  | 14+ (con extensión `unaccent`) |

### Instalación y ejecución

```bash
git clone <repository-url>
cd SGA-Renacer-Backend

# Habilitar extensión de búsqueda sin acentos (solo una vez)
psql -d sga_renacer -c "CREATE EXTENSION IF NOT EXISTS unaccent;"

# Compilar y correr
sbt compile
sbt run
```

El servidor estará disponible en **`http://localhost:8080`**.

---

## 📋 API Reference

El módulo de eventos y asistencia está documentado en [docs/asistencia.md](docs/asistencia.md), incluidas sus rutas y pruebas de concurrencia.

Las huellas digitales (lector DigitalPersona 4500U en otro PC) están documentadas en [docs/huellas.md](docs/huellas.md), incluido el contrato que debe cumplir el servicio `huella.familiarenacer.cl`.

Base URL: `http://localhost:8080`

CORS permite el origen exacto `https://sga.familiarenacer.cl`, credenciales y los encabezados `Content-Type` y `Authorization`. Todas las rutas publicadas cuentan con respuesta `OPTIONS` (204), incluidas las búsquedas, los miembros de familias y la anulación de egresos. Verificar los preflight sin conectarse a una base de datos con `sbt 'testOnly cl.familiarenacer.sga.CorsRoutesSpec'`.

> Todos los ejemplos usan `curl`. Reemplaza los IDs y datos de ejemplo según corresponda.

---

### 👤 Personas

CRUD completo de personas naturales. Cada persona se compone de una `Entidad` (datos base) + `PersonaNatural` (datos específicos).

| Método   | Endpoint               | Descripción                |
|----------|------------------------|----------------------------|
| `GET`    | `/api/personas`        | Listar todas las personas  |
| `POST`   | `/api/personas`        | Crear persona + entidad    |
| `GET`    | `/api/personas/:id`    | Obtener persona por ID     |
| `PUT`    | `/api/personas/:id`    | Actualizar persona         |
| `DELETE` | `/api/personas/:id`    | Eliminar persona           |

#### Ejemplo — `POST /api/personas`

```bash
curl -X POST http://localhost:8080/api/personas \
  -H "Content-Type: application/json" \
  -d '{
    "rut": "12.345.678-9",
    "telefono": "+56912345678",
    "correo": "juan@example.com",
    "direccion": "Calle Falsa 123",
    "comuna": "Quillota",
    "nombres": "Juan",
    "apellidos": "Pérez",
    "genero": "Masculino",
    "ocupacion": "Carpintero",
    "fechaNacimiento": "1990-05-15"
  }'
```

> Nota: Si el ítem ya existe en el catálogo, incluye `itemCatalogoId` con su valor; si es uno nuevo, omite ese campo y el backend lo creará automáticamente.

<details>
<summary>Respuesta exitosa — <code>201</code></summary>

```json
{
  "mensaje": "Persona registrada exitosamente",
  "id": 1
}
```
</details>

#### Ejemplo — `PUT /api/personas/:id`

```bash
curl -X PUT http://localhost:8080/api/personas/1 \
  -H "Content-Type: application/json" \
  -d '{
    "id": 1,
    "rut": "12.345.678-9",
    "tipoEntidad": "PersonaNatural",
    "telefono": "+56912345678",
    "correo": "nuevo@email.com",
    "direccion": "Calle Nueva 789",
    "comuna": "Quillota",
    "nombres": "Juan Carlos",
    "apellidos": "Pérez",
    "genero": "Masculino",
    "ocupacion": "Carpintero",
    "fechaNacimiento": "1990-05-15"
  }'
```

---

### 🏢 Instituciones

CRUD completo de instituciones y organizaciones.

| Método   | Endpoint                    | Descripción                     |
|----------|-----------------------------|---------------------------------|
| `GET`    | `/api/instituciones`        | Listar todas las instituciones  |
| `POST`   | `/api/instituciones`        | Crear institución + entidad     |
| `GET`    | `/api/instituciones/:id`    | Obtener institución por ID      |
| `PUT`    | `/api/instituciones/:id`    | Actualizar institución          |
| `DELETE` | `/api/instituciones/:id`    | Eliminar institución            |

#### Ejemplo — `POST /api/instituciones`

```bash
curl -X POST http://localhost:8080/api/instituciones \
  -H "Content-Type: application/json" \
  -d '{
    "rut": "76.543.210-K",
    "telefono": "+56933333333",
    "correo": "contacto@ong.cl",
    "direccion": "Av. Principal 100",
    "comuna": "Santiago",
    "razonSocial": "ONG Solidaria",
    "nombreFantasia": "Solidaria",
    "subtipoInstitucion": "ONG",
    "rubro": "Asistencia Social"
  }'
```

<details>
<summary>Respuesta exitosa — <code>201</code></summary>

```json
{
  "mensaje": "Institución registrada exitosamente",
  "id": 5
}
```
</details>

#### Ejemplo — `PUT /api/instituciones/:id`

```bash
curl -X PUT http://localhost:8080/api/instituciones/5 \
  -H "Content-Type: application/json" \
  -d '{
    "id": 5,
    "rut": "76.543.210-K",
    "tipoEntidad": "Institucion",
    "telefono": "+56933333333",
    "correo": "info@ong.cl",
    "direccion": "Av. Principal 200",
    "comuna": "Santiago",
    "razonSocial": "ONG Solidaria Chile",
    "nombreFantasia": "Solidaria",
    "subtipoInstitucion": "ONG",
    "rubro": "Asistencia Social"
  }'
```

---

### 🎭 Roles de Persona (Sub-recursos)

Los roles se modelan como **sub-recursos** de una persona. También existen **listados independientes** enriquecidos con datos de la persona.

#### Listados independientes

| Método | Endpoint              | Descripción                          |
|--------|-----------------------|--------------------------------------|
| `GET`  | `/api/beneficiarios`  | Listar todos los beneficiarios       |
| `GET`  | `/api/colaboradores`  | Listar todos los colaboradores       |
| `GET`  | `/api/trabajadores`   | Listar todos los trabajadores        |
| `GET`  | `/api/directivos`     | Listar todos los directivos          |

#### Beneficiario

| Método   | Endpoint                            | Descripción             |
|----------|-------------------------------------|-------------------------|
| `GET`    | `/api/personas/:id/beneficiario`    | Obtener info            |
| `POST`   | `/api/personas/:id/beneficiario`    | Asignar rol             |
| `PUT`    | `/api/personas/:id/beneficiario`    | Actualizar info         |
| `DELETE` | `/api/personas/:id/beneficiario`    | Remover rol             |

##### Ejemplo — `POST /api/personas/:id/beneficiario`

```bash
curl -X POST http://localhost:8080/api/personas/3/beneficiario \
  -H "Content-Type: application/json" \
  -d '{
    "personaId": 0,
    "familiaId": 1,
    "escolaridad": "Media Completa",
    "tallaRopa": "L",
    "observacionesMedicas": "Diabetes tipo 2"
  }'
```

> **Nota:** `personaId` se sobreescribe con el `:id` del path.

#### Colaborador

| Método   | Endpoint                            | Descripción             |
|----------|-------------------------------------|-------------------------|
| `GET`    | `/api/personas/:id/colaborador`     | Obtener info            |
| `POST`   | `/api/personas/:id/colaborador`     | Asignar rol             |
| `PUT`    | `/api/personas/:id/colaborador`     | Actualizar info         |
| `DELETE` | `/api/personas/:id/colaborador`     | Remover rol             |

##### Ejemplo — `POST /api/personas/:id/colaborador`

```bash
curl -X POST http://localhost:8080/api/personas/4/colaborador \
  -H "Content-Type: application/json" \
  -d '{
    "personaId": 0,
    "tipoColaborador": "Voluntario",
    "esAnonimo": false
  }'
```

#### Trabajador

| Método   | Endpoint                            | Descripción             |
|----------|-------------------------------------|-------------------------|
| `GET`    | `/api/personas/:id/trabajador`      | Obtener info            |
| `POST`   | `/api/personas/:id/trabajador`      | Asignar rol             |
| `PUT`    | `/api/personas/:id/trabajador`      | Actualizar info         |
| `DELETE` | `/api/personas/:id/trabajador`      | Remover rol             |

##### Ejemplo — `POST /api/personas/:id/trabajador`

```bash
curl -X POST http://localhost:8080/api/personas/5/trabajador \
  -H "Content-Type: application/json" \
  -d '{
    "personaId": 0,
    "cargo": "Asistente Social",
    "fechaIngreso": "2025-03-01"
  }'
```

#### Directivo

| Método   | Endpoint                            | Descripción             |
|----------|-------------------------------------|-------------------------|
| `GET`    | `/api/personas/:id/directivo`       | Obtener info            |
| `POST`   | `/api/personas/:id/directivo`       | Asignar rol             |
| `PUT`    | `/api/personas/:id/directivo`       | Actualizar info         |
| `DELETE` | `/api/personas/:id/directivo`       | Remover rol             |

##### Ejemplo — `POST /api/personas/:id/directivo`

```bash
curl -X POST http://localhost:8080/api/personas/6/directivo \
  -H "Content-Type: application/json" \
  -d '{
    "personaId": 0,
    "cargo": "Presidente",
    "firmaDigitalUrl": "/firmas/presidente.png"
  }'
```

---

### 👨‍👩‍👧‍👦 Familias

Gestión de familias y membresía de beneficiarios.

| Método   | Endpoint                                     | Descripción             |
|----------|----------------------------------------------|-------------------------|
| `GET`    | `/api/familias`                              | Listar familias         |
| `POST`   | `/api/familias`                              | Crear familia           |
| `GET`    | `/api/familias/:id`                          | Obtener familia         |
| `PUT`    | `/api/familias/:id`                          | Actualizar familia      |
| `DELETE` | `/api/familias/:id`                          | Eliminar familia        |
| `GET`    | `/api/familias/:id/beneficiarios`            | Listar miembros         |
| `POST`   | `/api/familias/:id/beneficiarios`            | Agregar miembro         |
| `DELETE` | `/api/familias/:id/beneficiarios/:personaId` | Remover miembro         |

#### Ejemplo — `POST /api/familias`

```bash
curl -X POST http://localhost:8080/api/familias \
  -H "Content-Type: application/json" \
  -d '{
    "id": 0,
    "nombreFamilia": "Familia Pérez",
    "puntosVulnerabilidad": 85,
    "jefeHogarId": 3
  }'
```

#### Ejemplo — `POST /api/familias/:id/beneficiarios`

```bash
curl -X POST http://localhost:8080/api/familias/1/beneficiarios \
  -H "Content-Type: application/json" \
  -d '{
    "personaId": 5
  }'
```

---

### 💰 Ingresos

Registro tipificado de ingresos (donaciones, compras, subvenciones).

| Método   | Endpoint                          | Descripción                      |
|----------|-----------------------------------|----------------------------------|
| `GET`    | `/api/ingresos`                   | Listar todos los ingresos        |
| `POST`   | `/api/ingresos/donacion`          | Donación monetaria               |
| `POST`   | `/api/ingresos/donacion-bienes`   | Donación de bienes               |
| `POST`   | `/api/ingresos/compra`            | Compra                           |
| `POST`   | `/api/ingresos/pecuniario`        | Ingreso pecuniario independiente |
| `POST`   | `/api/ingresos/subvencion`        | Subvención                       |
| `GET`    | `/api/ingresos/:id`               | Obtener ingreso por ID           |
| `DELETE` | `/api/ingresos/:id`               | Eliminar ingreso                 |

#### Ejemplo — `POST /api/ingresos/donacion`

```bash
curl -X POST http://localhost:8080/api/ingresos/donacion \
  -H "Content-Type: application/json" \
  -d '{
    "ingreso": {
      "origenEntidadId": 2,
      "responsableInternoId": 5,
      "fecha": "2026-02-27",
      "montoTotal": 50000,
      "tipoTransaccion": "Donacion",
      "estado": "Cerrado",
      "anotaciones": "Colecta municipal julio"
    },
    "donacion": {
      "ingresoId": 0,
      "propositoEspecifico": "Programa Invierno",
      "gestorId": 7
    },
    "pecuniario": {
      "ingresoId": 0,
      "cuentaDestinoId": 1,
      "metodoTransferencia": "Transferencia"
    }
  }'
```

> Nota: Si omites `fecha`, el backend usa automáticamente la fecha actual (`LocalDate.now()`), pero puedes enviarla para registrar movimientos de días anteriores.

<details>
<summary>Respuesta exitosa — <code>201</code></summary>

```json
{
  "id_ingreso": 10,
  "status": "registrado"
}
```
</details>

#### Ejemplo — `POST /api/ingresos/donacion-bienes`

```bash
curl -X POST http://localhost:8080/api/ingresos/donacion-bienes \
  -H "Content-Type: application/json" \
  -d '{
    "ingreso": {
      "origenEntidadId": 2,
      "responsableInternoId": 5,
      "fecha": "2026-02-27",
      "montoTotal": 30000,
      "tipoTransaccion": "Donacion",
      "estado": "Cerrado",
      "anotaciones": "Entrega campaña abrigo"
    },
    "donacion": {
      "ingresoId": 0,
      "propositoEspecifico": "Donación de ropa",
      "gestorId": 7
    },
    "items": [
      {
        "nombre": "Chaqueta Polar",
        "categoria": "Vestuario",
        "unidad": "Unidades",
        "cantidad": 10,
        "precio": 3000
      },
      {
        "nombre": "Tortilla de avena Carozzi",
        "codigoBarras": "7802095190016",
        "cantidad": 4,
        "precio": 0
      }
    ]
  }'
```

> `codigoBarras` es opcional por ítem. Con `itemCatalogoId` se usa ese ítem (y se le asigna el código si aún no tiene); sin él, se busca primero por código y luego por nombre, y si no existe se crea con el código (`origenDatos = "donacion"`). Las donaciones no cambian el precio de referencia de un ítem existente.

<details>
<summary>Respuesta exitosa — <code>201</code></summary>

```json
{
  "id_ingreso": 11,
  "mensaje": "Donación de bienes registrada exitosamente"
}
```
</details>

#### Ejemplo — `POST /api/ingresos/compra`

```bash
curl -X POST http://localhost:8080/api/ingresos/compra \
  -H "Content-Type: application/json" \
  -d '{
    "ingreso": {
      "origenEntidadId": 10,
      "responsableInternoId": 5,
      "fecha": "2026-02-27",
      "montoTotal": 120000,
      "tipoTransaccion": "Compra",
      "estado": "Cerrado",
      "anotaciones": "Compra operativa"
    },
    "compra": {
      "ingresoId": 0,
      "cuentaOrigenId": 1,
      "numeroFacturaBoleta": "F-001234",
      "montoNeto": 100840,
      "montoIva": 19160
    },
    "detalles": [
      {
        "id": 0,
        "ingresoId": 0,
        "itemCatalogoId": 5,
        "cantidad": 20,
        "precioUnitarioIngreso": 6000
      },
      {
        "codigoBarras": "7809591400144",
        "nombre": "Leche entera 1 L",
        "categoria": "Alimento",
        "unidad": "Litros",
        "cantidad": 12,
        "precioUnitarioIngreso": 990
      }
    ]
  }'
```

> Cada detalle acepta `itemCatalogoId`, o bien `codigoBarras` y/o `nombre` (+ `categoria`, `unidad` opcionales) para ubicar o crear el ítem (`origenDatos = "compra"`), con las mismas reglas que la donación de bienes. También se aceptan los nombres de donación de bienes: la lista como `items` (en vez de `detalles`) y `precio` / `unidadMedidaEstandar` como alias de `precioUnitarioIngreso` / `unidad`. Al registrar, anular o editar una compra se recalcula en la misma transacción el **precio de referencia** de cada ítem: mediana de `precioUnitarioIngreso` de las compras no anuladas de los últimos 180 días, redondeada a pesos. Sin compras en ese rango se conserva el valor existente.

<details>
<summary>Respuesta exitosa — <code>201</code></summary>

```json
{
  "id_ingreso": 12,
  "mensaje": "Compra registrada exitosamente"
}
```
</details>

#### Ejemplo — `POST /api/ingresos/subvencion`

```bash
curl -X POST http://localhost:8080/api/ingresos/subvencion \
  -H "Content-Type: application/json" \
  -d '{
    "ingreso": {
      "origenEntidadId": 15,
      "responsableInternoId": 5,
      "fecha": "2026-02-27",
      "montoTotal": 5000000,
      "tipoTransaccion": "Subvencion",
      "estado": "Abierto"
    },
    "subvencion": {
      "ingresoId": 0,
      "nombreProyecto": "Proyecto Invierno 2026",
      "fechaRendicionLimite": "2026-12-31"
    },
    "pecuniario": {
      "ingresoId": 0,
      "cuentaDestinoId": 1,
      "metodoTransferencia": "Transferencia"
    }
  }'
```

<details>
<summary>Respuesta exitosa — <code>201</code></summary>

```json
{
  "id_ingreso": 13,
  "mensaje": "Subvención registrada exitosamente"
}
```
</details>

#### Ejemplo — `GET /api/ingresos`

```bash
curl http://localhost:8080/api/ingresos
```

```json
[
  {
    "id": 42,
    "fecha": "2026-02-25",
    "tipo": "DonacionPecuniaria",
    "montoTotal": 50000,
    "estado": "Cerrado",
    "descripcion": "Programa Invierno"
  },
  {
    "id": 41,
    "fecha": "2026-02-24",
    "tipo": "DonacionBienes",
    "montoTotal": 30000,
    "estado": "Cerrado",
    "descripcion": "Donación de ropa"
  }
]
```

> Los posibles valores de `tipo` son `DonacionPecuniaria`, `DonacionBienes`, `Compra`, `Subvencion` e `IngresoPecuniario`. Se ordenan por fecha (más recientes primero) para servir como historial.

---

### 📤 Egresos

Registro unificado de egresos (pecuniarios y/o con detalle de ítems).

| Método   | Endpoint                                       | Descripción                                      |
|----------|------------------------------------------------|--------------------------------------------------|
| `POST`   | `/api/egresos`                                 | Crear egreso (con o sin `egreso_pecuniario`)    |
| `GET`    | `/api/egresos`                                 | Listar egresos con filtros opcionales            |
| `GET`    | `/api/egresos/:id`                             | Detalle (cabecera + pecuniario + detalles)       |
| `PUT`    | `/api/egresos/:id`                             | Actualizar egreso                                |
| `DELETE` | `/api/egresos/:id`                             | Eliminar egreso (revierte saldo y stock si no estaba anulado) |

Al editar un ingreso se ajusta el saldo de su cuenta; en las compras, también su egreso automático. Ese egreso no se edita, anula ni elimina por separado, y un egreso anulado no se edita.

`docs/revisar-saldos.sql` (solo lectura) lista las cuentas y compras descuadradas. Pruebas: `SaldosIntegrationSpec`, con una base desechable en `SALDOS_TEST_JDBC_URL`.

#### Ejemplo — `POST /api/egresos` (con detalles de ítems)

```bash
curl -X POST http://localhost:8080/api/egresos \
  -H "Content-Type: application/json" \
  -d '{
    "egreso": {
      "fecha": "2026-02-27",
      "tipoEgreso": "Ayuda Social",
      "montoTotal": 25000,
      "responsableInternoId": 5,
      "anotaciones": "Entrega por campaña de invierno",
      "destinoEntidadId": 3,
      "propositoEspecifico": "Apoyo social urgente"
    },
    "detalles": [
      {
        "itemCatalogoId": 1,
        "cantidad": 2
      }
    ]
  }'
```

#### Ejemplo — `POST /api/egresos` (pecuniario)

```bash
curl -X POST http://localhost:8080/api/egresos \
  -H "Content-Type: application/json" \
  -d '{
    "egreso": {
      "fecha": "2026-02-27",
      "tipoEgreso": "Consumo Interno",
      "montoTotal": 15000,
      "responsableInternoId": 5,
      "anotaciones": "Pago operativo de taller",
      "destinoEntidadId": 7,
      "propositoEspecifico": "Compra insumos taller"
    },
    "pecuniario": {
      "cuentaOrigenId": 2,
      "metodoTransferencia": "Transferencia"
    },
    "detalles": []
  }'
```

> Nota: La API aplica `fecha = hoy` cuando no se envía.  
> Nota: `montoTotal` viene directo cuando existe `pecuniario`; si hay `detalles`, se calcula sumando `cantidad * precioUnitarioPpp`.

---

### 📦 Catálogo de Inventario

Gestión de ítems de inventario, búsqueda y utilitarios.

| Método | Endpoint                               | Descripción                 |
|--------|----------------------------------------|-----------------------------|
| `GET`  | `/api/catalogo`                        | Listar todos los ítems      |
| `POST` | `/api/catalogo`                        | Crear ítem de catálogo      |
| `PUT`  | `/api/catalogo/:id`                    | Actualizar ítem             |
| `GET`  | `/api/catalogo/buscar?q=...`           | Buscar ítems por nombre     |
| `GET`  | `/api/catalogo/utilitarios`            | Categorías + unidades       |
| `GET`  | `/api/catalogo/utilitarios/categorias` | Solo categorías únicas      |
| `GET`  | `/api/catalogo/codigo/:codigo`         | Buscar por código de barras (catálogo local y Open Food Facts) |

Campos de `ItemCatalogo` además de los anteriores (siempre presentes, `null` si no hay dato):

| Campo                   | Tipo                 | Descripción |
|-------------------------|----------------------|-------------|
| `codigoBarras`          | `string \| null`     | EAN-8, UPC-A o EAN-13, solo dígitos, único en el catálogo |
| `origenDatos`           | `string \| null`     | `manual`, `openfoodfacts`, `compra` o `donacion` |
| `precioReferenciaFecha` | `string \| null`     | `yyyy-mm-dd` en que se calculó o fijó el precio de referencia |

`POST /api/catalogo` acepta `codigoBarras` y `origenDatos` opcionales; `PUT /api/catalogo/:id` acepta `codigoBarras` (ausente = se conserva, `null` o `""` = se borra). Código con dígito verificador inválido → `400`; código ya usado por otro ítem → `409 {"error": "..."}`.

**Precio de referencia:** mediana del precio unitario de las compras no anuladas de los últimos 180 días (pesos, sin decimales). Se recalcula con cada compra; si no hay compras recientes se mantiene el valor manual o el de la donación que creó el ítem.

**Migración:** `src/main/resources/catalogo-codigo-barras.sql`. El backend aplica al arrancar la parte de esquema (columnas e índice único parcial); el bloque `-- BACKFILL` (recalcular precios con la mediana y marcar `origen_datos = 'manual'`) se ejecuta a mano una vez con `psql -f`.

#### Ejemplo — `POST /api/catalogo`

```bash
curl -X POST http://localhost:8080/api/catalogo \
  -H "Content-Type: application/json" \
  -d '{
    "nombre": "Arroz Grado 2",
    "categoria": "Alimentos",
    "unidadMedidaEstandar": "Kilos",
    "precioReferencia": 1200,
    "codigoBarras": "7802095190016",
    "origenDatos": "openfoodfacts"
  }'
```

> Nota: El backend inicializa `stockActual`, `valorTotalStock` y `precioPromedioPonderado` en 0 automáticamente al crear un ítem.

<details>
<summary>Respuesta exitosa — <code>201</code></summary>

```json
{
  "id": 15,
  "mensaje": "Ítem registrado exitosamente en el catálogo"
}
```
</details>

#### Ejemplo — `GET /api/catalogo/codigo/:codigo`

Busca primero en el catálogo local y luego en [Open Food Facts](https://world.openfoodfacts.org) (timeout 4 s). La sugerencia **no se guarda**: se guarda cuando el usuario confirma, con `POST /api/catalogo` o al registrar la compra/donación con ese código.

```bash
curl http://localhost:8080/api/catalogo/codigo/7802095190016
```

| Caso | Respuesta |
|------|-----------|
| Está en el catálogo | `200 {"fuente": "catalogo", "item": ItemCatalogo, "sugerencia": null}` |
| Está en Open Food Facts | `200 {"fuente": "openfoodfacts", "item": null, "sugerencia": {"codigoBarras", "nombre", "marca", "cantidad", "categoria", "imagenUrl"}}` |
| No está en ninguno, u OFF falla o tarda | `404 {"error": "Producto no encontrado", "codigoBarras": "..."}` |
| Largo distinto de 8/12/13 o verificador incorrecto | `400 {"error": "Código de barras inválido"}` |

```json
{
  "fuente": "openfoodfacts",
  "item": null,
  "sugerencia": {
    "codigoBarras": "7802095190016",
    "nombre": "Tortilla de avena Carozzi",
    "marca": "Carozzi",
    "cantidad": null,
    "categoria": "Breads",
    "imagenUrl": "https://images.openfoodfacts.org/images/products/780/209/519/0016/front_en.7.400.jpg"
  }
}
```

#### Ejemplo — `PUT /api/catalogo/:id`

```bash
curl -X PUT http://localhost:8080/api/catalogo/15 \
  -H "Content-Type: application/json" \
  -d '{
    "id": 15,
    "nombre": "Arroz Integral",
    "categoria": "Alimentos",
    "unidadMedidaEstandar": "Kilos",
    "precioReferencia": 1500
  }'
```

---

### 🏦 Cuentas Financieras

Gestión de cajas/cuentas bancarias y consulta de movimientos.

| Método   | Endpoint                        | Descripción                    |
|----------|---------------------------------|--------------------------------|
| `GET`    | `/api/cuentas`                  | Listar todas las cuentas       |
| `POST`   | `/api/cuentas`                  | Crear cuenta                   |
| `GET`    | `/api/cuentas/:id`              | Obtener cuenta + saldo         |
| `PUT`    | `/api/cuentas/:id`              | Actualizar nombre              |
| `DELETE` | `/api/cuentas/:id`              | Eliminar (si no hay movimientos)|
| `GET`    | `/api/cuentas/:id/movimientos`  | Ver ingresos/egresos asociados |

#### Ejemplo — `POST /api/cuentas`

```bash
curl -X POST http://localhost:8080/api/cuentas \
  -H "Content-Type: application/json" \
  -d '{
    "nombre": "Caja Chica"
  }'
```

<details>
<summary>Respuesta exitosa — <code>201</code></summary>

```json
{
  "id": 2,
  "mensaje": "Cuenta creada exitosamente"
}
```
</details>

#### Ejemplo — `PUT /api/cuentas/:id`

```bash
curl -X PUT http://localhost:8080/api/cuentas/2 \
  -H "Content-Type: application/json" \
  -d '{
    "nombre": "Banco Estado - Cuenta Corriente"
  }'
```

#### Ejemplo — `GET /api/cuentas/:id/movimientos` (respuesta)

```json
{
  "ingresos": [
    {
      "id": 5,
      "origenEntidadId": 2,
      "tipoTransaccion": "Donacion",
      "montoTotal": 50000,
      "estado": "Cerrado"
    }
  ],
  "egresos": [
    {
      "id": 8,
      "origenEntidadId": 10,
      "tipoTransaccion": "Compra",
      "montoTotal": 120000,
      "estado": "Cerrado"
    }
  ]
}
```

---

### 📝 Solicitudes de Materiales

Creación y gestión de solicitudes internas de recursos.

| Método | Endpoint               | Descripción                      |
|--------|------------------------|----------------------------------|
| `GET`  | `/api/solicitudes`     | Listar todas las solicitudes     |
| `POST` | `/api/solicitudes`     | Crear solicitud con ítems        |
| `GET`  | `/api/solicitudes/:id` | Obtener solicitud + ítems        |
| `PUT`  | `/api/solicitudes/:id` | Actualizar estado / autorizar    |

#### Ejemplo — `POST /api/solicitudes`

```bash
curl -X POST http://localhost:8080/api/solicitudes \
  -H "Content-Type: application/json" \
  -d '{
    "solicitud": {
      "id": 0,
      "solicitanteId": 7,
      "programa": "Taller de Carpintería",
      "fechaSolicitud": "2026-02-20T10:00:00",
      "estado": "Pendiente",
      "autorizadorId": null
    },
    "items": [
      {
        "id": 0,
        "solicitudId": null,
        "itemCatalogoId": 5,
        "descripcionManual": null,
        "cantidadRequerida": 10,
        "cantidadEntregada": null
      },
      {
        "id": 0,
        "solicitudId": null,
        "itemCatalogoId": null,
        "descripcionManual": "Tornillos 2 pulgadas",
        "cantidadRequerida": 100,
        "cantidadEntregada": null
      }
    ]
  }'
```

<details>
<summary>Respuesta exitosa — <code>201</code></summary>

```json
{
  "mensaje": "Solicitud recibida",
  "items_count": 2
}
```
</details>

#### Ejemplo — `PUT /api/solicitudes/:id`

```bash
curl -X PUT http://localhost:8080/api/solicitudes/1 \
  -H "Content-Type: application/json" \
  -d '{
    "estado": "Aprobado",
    "autorizadorId": 2
  }'
```

---

### 🔍 Entidades (Búsqueda Unificada)

Búsqueda cross-type y verificación de RUT.

| Método | Endpoint                          | Descripción              |
|--------|-----------------------------------|--------------------------|
| `GET`  | `/api/entidades?tipo=...&q=...`   | Buscar entidades         |
| `GET`  | `/api/entidades/existe-rut?rut=...` | Verificar si RUT existe |
| `POST` | `/api/entidades/actualizar`       | Actualizar persona (legacy) |

#### Ejemplo — `POST /api/entidades/actualizar`

```bash
curl -X POST http://localhost:8080/api/entidades/actualizar \
  -H "Content-Type: application/json" \
  -d '{
    "id": 1,
    "rut": "12.345.678-9",
    "tipoEntidad": "PersonaNatural",
    "telefono": "+56912345678",
    "correo": "actualizado@email.com",
    "direccion": "Nueva Dirección 456",
    "comuna": "Viña del Mar",
    "nombres": "Juan Carlos",
    "apellidos": "Pérez López",
    "genero": "Masculino",
    "ocupacion": "Albañil",
    "fechaNacimiento": "1990-05-15"
  }'
```

#### Ejemplo — `GET /api/entidades` (búsqueda)

```bash
# Buscar personas por texto
curl "http://localhost:8080/api/entidades?tipo=Persona&q=Juan"

# Verificar si un RUT ya existe
curl "http://localhost:8080/api/entidades/existe-rut?rut=12.345.678-9"
```

---

## 🔧 Detalles Técnicos

### Stack Tecnológico

| Componente     | Tecnología          |
|----------------|---------------------|
| Web Framework  | Cask                |
| ORM            | Quill (PostgreSQL)  |
| JSON           | Play JSON           |
| Base de Datos  | PostgreSQL 14+      |
| Lenguaje       | Scala 2.13          |

### CORS

Configurado para `http://localhost:5173`. Todos los endpoints mutables incluyen handlers `OPTIONS` para requests preflight.

### Búsqueda Avanzada

- **Sin acentos**: Usa la extensión `unaccent` de PostgreSQL
- **Ranking de relevancia**: Prioriza coincidencias por prefijo
- **Multi-campo**: Busca en nombres, apellidos, razón social, RUT, ocupación, anotaciones, nombre fantasía

### Convenciones

| Concepto           | Formato / Valores                              |
|--------------------|-------------------------------------------------|
| Fechas             | ISO 8601 (`YYYY-MM-DD` / `YYYY-MM-DDTHH:mm:ss`)|
| RUT                | Con puntos y guión: `12.345.678-9`              |
| Estados transacción| `Pendiente`, `Cerrado`, `Anulado`               |
| Tipos de entidad   | `Persona`, `Institucion`                        |

### Códigos de Error

| Código | Significado                              |
|--------|------------------------------------------|
| `200`  | Éxito                                    |
| `201`  | Recurso creado                           |
| `204`  | Sin contenido (preflight CORS)           |
| `400`  | Request inválido / error de validación   |
| `404`  | Recurso no encontrado                    |
| `409`  | Conflicto (RUT duplicado, FK constraint) |
| `500`  | Error interno del servidor               |

Formato de error estándar:
```json
{ "error": "Descripción del error" }
```

---

## 📦 Estructura del Proyecto

```
src/main/scala/cl/familiarenacer/sga/
├── api/
│   ├── ApiSupport.scala                # Trait compartido (CORS, respond, JSON formatters)
│   ├── SgaApiApp.scala                 # Entry point — orquesta todas las rutas
│   └── routes/
│       ├── PersonasRoutes.scala        # /api/personas + /api/personas/:id/rol
│       ├── EntidadesRoutes.scala       # /api/entidades (búsqueda unificada)
│       ├── InstitucionesRoutes.scala   # /api/instituciones
│       ├── RolesRoutes.scala           # /api/beneficiarios, colaboradores, etc.
│       ├── FamiliasRoutes.scala        # /api/familias
│       ├── IngresosRoutes.scala        # /api/ingresos/*
│       ├── EgresosRoutes.scala         # /api/egresos/*
│       ├── CatalogoRoutes.scala        # /api/catalogo
│       ├── CuentasRoutes.scala         # /api/cuentas
│       └── SolicitudesRoutes.scala     # /api/solicitudes
├── modelos/
│   ├── Base.scala                      # Entidad, Familia, CuentaFinanciera
│   ├── Personas.scala                  # PersonaNatural, Institucion, Roles
│   ├── Inventario.scala                # ItemCatalogo
│   ├── Ingresos.scala                  # IngresoRecurso, Donacion, Compra, Subvencion
│   ├── Egresos.scala                   # EgresoRecurso, AyudaSocial, ConsumoInterno
│   ├── Solicitudes.scala              # SolicitudMaterial, ItemSolicitud
│   └── Dto.scala                       # DTOs compartidos
└── repositorios/
    ├── DB.scala                        # Configuración de base de datos
    ├── EntidadRepository.scala         # CRUD de entidades + búsqueda unificada
    ├── InstitucionRepository.scala     # CRUD de instituciones
    ├── RolesRepository.scala           # Sub-roles de persona
    ├── FamiliaRepository.scala         # Familias + membresía
    ├── DonacionRepository.scala        # Todos los tipos de ingreso
    ├── EgresoRepository.scala          # Todos los tipos de egreso
    ├── SolicitudRepository.scala       # CRUD de solicitudes
    ├── CuentaFinancieraRepository.scala # Cuentas + movimientos
    └── InventarioRepository.scala      # Inventario + catálogo
```

---

## 🔐 Seguridad

### Autenticación con Authentik

Toda ruta exige `Authorization: Bearer <token>` con el token de acceso que el frontend recibe de Authentik (proveedor `sga-renacer`). El backend verifica firma RS256 contra el JWKS del proveedor, emisor, audiencia (`sga-renacer-frontend`) y vencimiento. Reglas en `auth/Autenticacion.scala`:

| Requisito | Rutas |
|-----------|-------|
| Pública | `OPTIONS`; `GET /api/personas/:id/foto` y `GET /api/ingresos/compra/boleta/:id/download` (se cargan como `<img>`/enlace); `GET /.well-known/oauth-protected-resource[/mcp]`, `GET /.well-known/oauth-authorization-server`, `GET /.well-known/openid-configuration` y `POST /oauth/register` (servidor MCP, ver [docs/mcp.md](docs/mcp.md)) |
| Administrador (`renacer-admin`) | `/api/usuarios/**`; `/api/accesos/**` salvo `GET /mios`; crear eventos o campañas; editar o anular ingresos y egresos; eliminar egresos; entregar solicitudes; cualquier ruta de `/api` sin regla propia |
| Registro compartido (o admin) | Todo lo que cuelga de `/api/asistencia/eventos/:id` y `/api/campanas/:id`, incluido borrar |
| Sección Entidades (o admin) | `/api/entidades/**`, `/api/personas/**`, `/api/instituciones`, `/api/etiquetas`, `/api/beneficiarios`, `/api/colaboradores`, `/api/trabajadores`, `/api/directivos`, `/api/huellero/**`, salvo lo indicado abajo |
| Sección Familias, Catálogo o Cuentas (o admin) | `/api/familias/**`; `PUT /api/catalogo/:id`; `/api/cuentas/**`, salvo `GET /api/cuentas` |
| Cualquier evento o campaña compartidos, o la sección (o admin) | `GET /api/personas/:id/apoderados` y `/personas-a-cargo` (Entidades), `GET /api/personas/:id/familias` (Entidades o Familias) |
| Operación diaria (`renacer-miembros` o admin) | `GET /api/accesos/mios`; el resto de ingresos, egresos y solicitudes; tareas; ubicaciones; `GET` y `POST /api/catalogo`, sus búsquedas y utilitarios; `POST /api/personas/rapida`; `GET` y `POST /api/personas/:id/huellas`; `GET /api/huellero/estado`; los listados `GET` de entidades, personas, cuentas, eventos y campañas (con datos limitados); `/mcp` |

Sin token o con token inválido: `401`. Con token pero sin el grupo: `403`.

El proveedor de Authentik debe tener **clave de firma RS256** (si no, firma con HS256 y el JWKS queda vacío: todo da 401).

| Variable | Valor por defecto | Uso |
|----------|-------------------|-----|
| `AUTH_MODE` | `enforce` | `enforce` rechaza; `log` deja pasar y escribe en consola qué rechazaría (para desplegar sin cortar); `off` no revisa |
| `AUTHENTIK_ISSUER` | `https://auth.slaksis.com/application/o/sga-renacer/` | Emisor esperado; el JWKS se lee de `<issuer>jwks/` |
| `AUTHENTIK_CLIENT_ID` | `sga-renacer-frontend` | Audiencia esperada |
| `AUTHENTIK_URL` | `https://auth.slaksis.com` | API de Authentik para administrar usuarios |
| `AUTHENTIK_ADMIN_TOKEN` | — | Token de la cuenta de servicio `sga-backend` (rol `sga-admin-usuarios`). Nunca en el frontend |
| `AUTHENTIK_MEMBER_GROUP` / `AUTHENTIK_ADMIN_GROUP` / `AUTHENTIK_GATE_ADMIN_GROUP` | `renacer-miembros` / `renacer-admin` / `renacer-puerta` | Grupos del SGA |
| `AUTHENTIK_USER_PATH` | `renacer` | Ruta de los usuarios de Renacer en Authentik |
| `MCP_PUBLIC_URL` | `https://api.familiarenacer.cl/mcp` | URL pública del servidor MCP ([docs/mcp.md](docs/mcp.md)); cambiarla solo en local u otro dominio |

### Accesos compartidos (`/api/accesos`)

Un administrador puede dar a un miembro acceso a un evento, a una campaña o a una sección completa, con vencimiento opcional. Dentro de lo compartido, el invitado puede lo mismo que un administrador, incluido borrar. Solo un administrador comparte, saca invitados y crea eventos o campañas.

| Método | Endpoint | Quién | Descripción |
|--------|----------|-------|-------------|
| `GET` | `/api/accesos/mios` | Miembro | `{ esAdmin, secciones, eventos, campanas }` vigentes, sin caché. Un admin recibe `esAdmin: true` y listas vacías |
| `GET` | `/api/accesos/usuarios` | Admin | Miembros activos que no son admin: `[{ id, nombre }]` |
| `GET` | `/api/accesos?tipo=&recursoId=` | Admin | Accesos vigentes de ese registro o sección |
| `POST` | `/api/accesos` | Admin | `{ tipo, recursoId, usuarioId, venceEn }`. `201` si es nuevo; `200` si ya existía y cambia `venceEn` |
| `DELETE` | `/api/accesos/:id` | Admin | Saca el acceso |

`tipo`: `evento_asistencia` y `campana` (requieren `recursoId`); `entidades`, `familias`, `catalogo` y `cuentas` (`recursoId` null). `venceEn`: fecha futura ISO-8601 (hasta el año 9999), o null para que dure hasta que un admin lo saque.

- El permiso se liga al `sub` de Authentik y se consulta en la base en cada petición, sin caché: sacarlo o vencer corta el acceso en la siguiente. Si la consulta falla no se concede nada: lo que depende de un acceso (incluidos los listados de eventos y campañas y `GET /mios`) responde `503`, y la operación diaria sigue con los datos mínimos.
- Los listados de eventos y campañas traen solo lo compartido con quien consulta.
- Sin la sección, los listados que usan los formularios traen datos mínimos: `GET /api/personas` solo identificación (más correo y `fotoUrl` en la ficha cuyo correo es el del token); `GET /api/entidades` no busca en ocupación ni anotaciones; `GET /api/cuentas` deja `saldoActual` en null; el catálogo omite `valorTotalStock`, `origenDatos` y `precioReferenciaFecha`.
- Compartir una campaña o la sección Familias permite llegar a datos de contacto y de ficha de las personas que se agreguen ahí.
- Las tareas con registros vinculados se ven según el acceso a esos registros: ver «Quién ve una tarea» más abajo.
- Compartir, cambiar el vencimiento y sacar quedan en `auditoria` (`objetivo_tipo` = `acceso_compartido`) con el administrador real.
- Tabla `acceso_compartido` (`accesos.sql`, se crea al arrancar). Al borrar un evento o una campaña se borran sus accesos.
- Con `AUTH_MODE` `log` u `off` y sin usuario identificado, los datos no se filtran, pero administrar accesos exige un administrador identificado.

Pruebas: `AccesosIntegrationSpec`, con una base desechable en `ACCESOS_TEST_JDBC_URL`.

### Cambios en conjunto en campañas y asistencia

| Método | Endpoint | Cuerpo |
|--------|----------|--------|
| `PUT` | `/api/campanas/:id/valores-lote` | `{ columnaId, columnaVersion, celdas: [{ participanteId, padrinoId?, valor, version }] }` |
| `PUT` | `/api/asistencia/eventos/:eventoId/valores-lote` | `{ columnaId, celdas: [{ asistenciaId, valor, version }] }` |

- Guardan de 1 a 2000 celdas de una misma columna, sin repetir, **todas o ninguna**, con los mismos permisos que editar una celda. Devuelven `{ celdas }` con las versiones nuevas (y `actualizadoEn` en campañas).
- `version` es la que se está viendo (0 si la celda está vacía). Cada celda lleva su valor: Deshacer es el mismo llamado con los valores anteriores y las versiones devueltas.
- Si alguna celda no se puede guardar responde `409` con `{ error, conflictos: [{ participanteId o asistenciaId, padrinoId?, motivo }] }` y todas las que fallan. Motivos: `cambio` (otra versión), `no_existe` (la fila), `sin_padrino` (marcar ficha enviada o agradecimiento sin padrino) y `padrino_no_existe`.
- Valor inválido: `400`. Columna borrada: `404`. Columna con otra versión o campaña cerrada: `409` sin `conflictos`.
- Campañas admite columnas `boolean`, `text`, `number`, `select` y `rating`; `whatsapp` y `ficha` responden `400`.
- En las columnas por padrino, `padrinoId` es obligatorio si el participante tiene padrino, también para el principal; sin él la celda es un conflicto `cambio`. En las demás columnas no se envía (`400`).

Pruebas: `CampanasIntegrationSpec` (`CAMPANAS_TEST_JDBC_URL`), `AsistenciaIntegrationSpec` (`ASISTENCIA_TEST_JDBC_URL`) y `AccesosIntegrationSpec`.

### Tareas (`/api/tareas`, miembros y administradores)

| Método | Endpoint | Descripción |
|--------|----------|-------------|
| `GET` | `/api/tareas` | Lista. Query: `estado` y `prioridad` (varios separados por coma), `orden` (`reciente` o `posicion`), `mias`, `q`, `responsable`, `vinculoTipo` + `vinculoId` (tareas de un registro; juntos o ninguno), `editables` (abiertas que puedes editar), `limite`, `offset` |
| `POST` | `/api/tareas` | `{ descripcion, responsableId, sinResponsable?, vinculos?: [{ tipo, id }], prioridad?, fechaLimite? }`. También acepta `vinculo` (uno); se unen sin duplicados |
| `GET` | `/api/tareas/:id` | Detalle con `historial` y `tiempos` |
| `PUT` | `/api/tareas/:id` | `{ descripcion, prioridad, fechaLimite, version }`; reemplaza los tres campos |
| `DELETE` | `/api/tareas/:id` | Elimina la tarea con su historial y tiempos. Solo un admin |
| `POST` | `/api/tareas/:id/vinculos` | `{ vinculos: [{ tipo, id }] }`, de 1 a 200: adjunta todos o ninguno e ignora los que ya tenía |
| `DELETE` | `/api/tareas/:id/vinculos/:tipo/:vinculoId` | Quita un registro de la tarea |
| `PUT` | `/api/tareas/:id/responsable` | `{ responsableId, sinResponsable?, version }` |
| `PUT` | `/api/tareas/:id/estado` | `{ estado, version }`; queda arriba de la columna |
| `PUT` | `/api/tareas/:id/mover` | `{ estado, version, antesDe, despuesDe }`; como máximo una referencia, y sin ninguna queda arriba |
| `POST` | `/api/tareas/:id/temporizador/iniciar` y `/detener` | Temporizador propio, sin cuerpo |
| `GET` | `/api/tareas/:id/destino`, `/tipos`, `/destinos`, `/responsables` | Primer registro vinculado y datos para los formularios |

- Estados: `pendiente` (se muestra como «Por hacer»), `en_curso`, `lista_para_verificar` y `cerrada`. Prioridades: `sin_prioridad`, `baja`, `media`, `alta` y `urgente`. `fechaLimite`: `AAAA-MM-DD` o null.
- Editar, reasignar, mover, cerrar y medir el tiempo lo pueden hacer el responsable, quien creó la tarea y los administradores. Cualquier miembro puede crear tareas y asignarlas a otro miembro o a un administrador.
- `responsableId` null es quien llama; con `sinResponsable: true` la tarea queda sin nadie y `responsableNombre` es null.
- El orden del tablero es el mismo para todos. Reordenar dentro de una columna no sube `version` ni queda en el historial; cambiar de columna sí. Si la tarea de referencia no existe, no es visible o está en otra columna, responde `409`.
- Cada persona tiene como máximo un temporizador activo: iniciar otro detiene el anterior. Cerrar una tarea detiene todos los suyos y reasignarla, el del responsable anterior.
- Cada tarea trae `vinculos: [{ tipo, id, nombre, ruta, disponible, puedeQuitar }]` en el orden en que se adjuntaron (hasta 200) y `vinculo`, el primero, por compatibilidad. Si quien consulta no tiene acceso al registro, o ya no existe, `disponible` es false y `nombre` y `ruta` son null, sin distinguir el caso.
- Adjuntar y quitar exigen poder editar la tarea y que esté abierta. No piden `version` ni la suben, y quedan en el historial (`registros_adjuntados` y `registros_quitados`, con sus `vinculos`).
- En el `historial`, cada evento trae `vinculos: [{ tipo, id }]` y `vinculosOcultos`. A quien no es administrador se le omiten los registros que ya no están en la tarea y a los que no tiene acceso o que se borraron, sin distinguir el caso; `vinculosOcultos` dice cuántos (0 si no hay).
- Tablas `tarea`, `tarea_vinculo`, `tarea_evento` y `tarea_tiempo` (`tareas.sql`, se crean y actualizan al arrancar). Un trigger copia a `tarea_vinculo` el de las tareas que inserte una versión anterior del backend.
- `tarea.vinculo_tipo` y `vinculo_id` son solo para esa versión anterior, que mira un registro por tarea: guardan el más restrictivo (personas, instituciones, familias, catálogo y cuentas; luego solicitudes; luego campañas, eventos y sus registros; al final ingresos y egresos; a igualdad, el primero adjuntado). Así no muestra de más al convivir o volver atrás. Límite aceptado: con dos registros restrictivos distintos, por ejemplo dos campañas, solo mira uno. También puede ocultar la tarea a quien la creó o a su responsable si hay un registro de sección o una solicitud ajena.

#### Quién ve una tarea

- Administración ve todas. Quien la creó y su responsable ven siempre las suyas, tengan o no acceso a sus registros.
- Los demás miembros la ven solo si tienen acceso a **todos** sus registros; sin registros, la ven todos. Así, adjuntar solo puede restringir quién la ve. Una tarea oculta responde lo mismo que una inexistente.
- Acceso a un registro: campañas, eventos y sus registros, si se tienen compartidos; solicitudes, solo las propias (por correo); ingresos y egresos, cualquier miembro; personas, instituciones, familias, ítems de catálogo y cuentas, con la sección compartida. Un registro borrado no da acceso, salvo el de un ingreso o egreso, que no afecta quién ve la tarea.
- Ver la tarea no da acceso al registro. Para buscar, adjuntar, abrir o filtrar por un registro hay que tener acceso a él. Si no se pueden leer los accesos compartidos, eso responde `503` en los tipos que dependen de ellos, y esos registros aparecen como no disponibles.
- Quitar un registro puede abrir la tarea a más personas: solo lo quita quien tiene acceso a él, o administración.
- El responsable debe poder ver las solicitudes vinculadas y, si hay personas, instituciones, familias, ítems o cuentas, ser administrador, salvo que sea quien llama y tenga la sección. Al crear y asignar se revisan todos los registros; al adjuntar, solo los nuevos (`400`).

Pruebas: `TareasIntegrationSpec`, con una base desechable en `TAREAS_TEST_JDBC_URL`.

### Usuarios (`/api/usuarios`, solo administradores)

| Método | Endpoint | Descripción |
|--------|----------|-------------|
| `GET` | `/api/usuarios` | Usuarios de Renacer |
| `GET` | `/api/usuarios/existe?username=` | `{ "existe": bool }` |
| `POST` | `/api/usuarios` | `{ name, email, username?, password?, isAdmin, isGateAdmin }`; queda en `renacer-miembros` |
| `PATCH` | `/api/usuarios/:id` | `{ name?, email?, isActive? }` |
| `POST` | `/api/usuarios/:id/password` | `{ password }` (mínimo 8) |
| `POST` | `/api/usuarios/:id/admin` · `/puerta` | `{ valor: bool }` |
| `DELETE` | `/api/usuarios/:id` | Elimina el usuario |
| `GET` | `/api/usuarios/auditoria?limite=100` | Quién cambió qué |

La cuenta de servicio tiene permisos globales sobre usuarios, así que **el backend limita el alcance**: solo toca usuarios del grupo de miembros (en cualquier carpeta de Authentik) que no son superusuarios ni cuentas de servicio; `akadmin` y el resto responden 404. Los usuarios nuevos se crean en la carpeta `renacer`. Cada cambio queda en la tabla `auditoria` con la persona real del token; nunca se guardan contraseñas. Un administrador no puede quitarse su propio permiso ni borrarse.

- Validación de formato RUT chileno
- Transacciones atómicas para operaciones críticas
- Bloqueo pesimista (`SELECT ... FOR UPDATE`) en actualizaciones de inventario
- Integridad referencial a nivel de base de datos
- Violaciones de FK retornan `409 Conflict`

---

## 📞 Contacto

Para reportar problemas o sugerencias, crea un issue en el repositorio del proyecto.
