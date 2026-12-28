package cl.familiarenacer.sga.repositorios

import cl.familiarenacer.sga.modelos.{CuentaFinanciera, ItemCatalogo}
import io.getquill._

/** Único lugar que mueve saldos de cuentas y stock valorizado. Debe usarse dentro de una transacción. */
class Existencias(val ctx: PostgresJdbcContext[SnakeCase.type]) {
  import ctx._

  def ajustarSaldoCuenta(cuentaId: Int, delta: BigDecimal): Unit = {
    val cero = BigDecimal(0)
    val filas = ctx.run(
      query[CuentaFinanciera]
        .filter(_.id == lift(cuentaId))
        .update(c => c.saldoActual -> Option(c.saldoActual.getOrElse(lift(cero)) + lift(delta)))
    )
    if (filas == 0) throw new IllegalArgumentException(s"Cuenta financiera con ID $cuentaId no existe")
  }

  /** Stock y valor total del ítem, con su fila bloqueada hasta el fin de la transacción. */
  def bloquear(itemId: Int): (BigDecimal, BigDecimal) = {
    val item = ctx.run(query[ItemCatalogo].filter(_.id == lift(itemId)).forUpdate).headOption
      .getOrElse(throw new IllegalArgumentException(s"Item con ID $itemId no existe"))
    (item.stockActual.getOrElse(BigDecimal(0)), item.valorTotalStock.getOrElse(BigDecimal(0)))
  }

  /** Guarda stock y valor total, y recalcula el precio promedio ponderado. */
  def guardar(itemId: Int, stock: BigDecimal, valorTotal: BigDecimal): Unit = {
    val ppp = if (stock > 0) (valorTotal / stock).setScale(4, BigDecimal.RoundingMode.HALF_UP) else BigDecimal(0)
    ctx.run(query[ItemCatalogo].filter(_.id == lift(itemId)).update(
      _.stockActual -> lift(Option(stock)),
      _.valorTotalStock -> lift(Option(valorTotal)),
      _.precioPromedioPonderado -> lift(Option(ppp))
    ))
    ()
  }

  def sumar(itemId: Int, cantidad: BigDecimal, precio: BigDecimal): Unit = {
    val (stock, valorTotal) = bloquear(itemId)
    guardar(itemId, stock + cantidad, valorTotal + cantidad * precio)
  }
}
