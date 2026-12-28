-- Revisión de saldos. Solo lectura: no modifica nada.
-- CONSULTA 1: cuentas cuyo saldo guardado no coincide con sus movimientos vigentes.
-- Las cuentas nacen en 0, así que un saldo inicial cargado a mano también aparece como diferencia.
WITH movimientos AS (
  SELECT p.cuenta_destino_id AS cuenta_id, coalesce(i.monto_total, 0) AS monto
  FROM ingreso_pecuniario p JOIN ingreso_recurso i ON i.id = p.ingreso_id
  WHERE lower(coalesce(i.estado, '')) <> 'anulado'
  UNION ALL
  SELECT c.cuenta_origen_id, -coalesce(i.monto_total, 0)
  FROM ingreso_compra c JOIN ingreso_recurso i ON i.id = c.ingreso_id
  WHERE lower(coalesce(i.estado, '')) <> 'anulado'
  UNION ALL
  -- El egreso automático de una compra es su reflejo: la compra ya se contó arriba.
  SELECT p.cuenta_origen_id, -coalesce(e.monto_total, 0)
  FROM egreso_pecuniario p JOIN egreso_recurso e ON e.id = p.egreso_id
  WHERE lower(coalesce(e.estado, '')) <> 'anulado' AND coalesce(e.proposito_especifico, '') !~ '^Compra asociada al ingreso [0-9]+$'
)
SELECT c.id, c.nombre, coalesce(c.saldo_actual, 0) AS saldo_guardado, coalesce(sum(m.monto), 0) AS saldo_calculado,
       coalesce(c.saldo_actual, 0) - coalesce(sum(m.monto), 0) AS diferencia
FROM cuenta_financiera c LEFT JOIN movimientos m ON m.cuenta_id = c.id
GROUP BY c.id, c.nombre, c.saldo_actual
HAVING coalesce(c.saldo_actual, 0) <> coalesce(sum(m.monto), 0)
ORDER BY c.id;

-- CONSULTA 2: compras cuyo egreso automático falta o no coincide en monto, cuenta o estado.
SELECT i.id AS ingreso_id, i.fecha, i.estado AS estado_compra, i.monto_total AS monto_compra, c.cuenta_origen_id AS cuenta_compra,
       e.id AS egreso_id, e.estado AS estado_egreso, e.monto_total AS monto_egreso, p.cuenta_origen_id AS cuenta_egreso
FROM ingreso_compra c
JOIN ingreso_recurso i ON i.id = c.ingreso_id
LEFT JOIN egreso_recurso e ON e.proposito_especifico = 'Compra asociada al ingreso ' || i.id
LEFT JOIN egreso_pecuniario p ON p.egreso_id = e.id
WHERE e.id IS NULL
   OR e.monto_total IS DISTINCT FROM i.monto_total
   OR p.cuenta_origen_id IS DISTINCT FROM c.cuenta_origen_id
   OR (lower(coalesce(e.estado, '')) = 'anulado') <> (lower(coalesce(i.estado, '')) = 'anulado')
ORDER BY i.id;
