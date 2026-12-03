package com.gimnasio.api.config;

import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

import java.util.Set;

/**
 * Listas blancas de campos por los que se permite ordenar cada listado paginado.
 *
 * Spring Data traduce cualquier propiedad válida de la entidad JPA en el {@code ORDER BY}
 * (incluyendo relaciones y columnas internas como hashes o datos de auditoría). Validar
 * contra una lista explícita evita filtrar ordenamientos sobre campos que la API no expone
 * y responde con el mismo formato 400 que {@link GlobalExceptionHandler} usa para campos
 * inexistentes.
 */
public final class OrdenamientoPermitido {

    public static final Set<String> USUARIOS = Set.of(
            "id", "nombre", "rol", "activo"
    );

    public static final Set<String> CLIENTES = Set.of(
            "id", "nombre", "apellido", "documento", "telefono", "email", "estado", "ordenEstado"
    );

    public static final Set<String> PAGOS = Set.of(
            "id", "fechaPago", "fechaVencimiento", "montoAbonado", "anulado",
            "cliente.apellido", "cliente.nombre"
    );

    private OrdenamientoPermitido() {
    }

    public static void validar(Pageable pageable, Set<String> camposPermitidos) {
        if (pageable == null || pageable.getSort().isUnsorted()) {
            return;
        }
        for (Sort.Order orden : pageable.getSort()) {
            if (!camposPermitidos.contains(orden.getProperty())) {
                throw new IllegalArgumentException("No se puede ordenar por '" + orden.getProperty() + "'");
            }
        }
    }
}
