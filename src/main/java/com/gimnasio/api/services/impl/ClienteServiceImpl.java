package com.gimnasio.api.services.impl;

import com.gimnasio.api.dto.ClienteRequest;
import com.gimnasio.api.dto.ClienteResponse;
import com.gimnasio.api.dto.PaginaResponse;
import com.gimnasio.api.exceptions.RecursoDuplicadoException;
import com.gimnasio.api.exceptions.RecursoNoEncontradoException;
import com.gimnasio.api.models.Cliente;
import com.gimnasio.api.models.Pago;
import com.gimnasio.api.models.enums.EstadoCliente;
import com.gimnasio.api.repositories.ClienteRepository;
import com.gimnasio.api.repositories.PagoRepository;
import com.gimnasio.api.security.ClienteRefreshTokenService;
import com.gimnasio.api.services.ClienteService;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Implementación de la lógica de negocio para la gestión de Clientes.
 */
@Service
@RequiredArgsConstructor
public class ClienteServiceImpl implements ClienteService {

    // Sin 0/O ni 1/I: se dicta en persona (o por teléfono) y esos pares se confunden fácil.
    private static final String ALFABETO_CODIGO_ACTIVACION = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final int LARGO_CODIGO_ACTIVACION = 8;
    private static final SecureRandom RANDOM = new SecureRandom();
    // Ya normalizado, o sea sin puntos ni guiones. Un DNI argentino tiene 7 u 8 dígitos;
    // seis es el piso que deja pasar documentos extranjeros cortos sin aceptar un typo.
    private static final int LARGO_MINIMO_DOCUMENTO = 6;
    private static final int MAX_BYTES_CONTRASENA = 72;

    private final ClienteRepository clienteRepository;
    private final PagoRepository pagoRepository;
    private final PasswordEncoder passwordEncoder;
    private final ClienteRefreshTokenService clienteRefreshTokenService;


    // Privado: dejó de estar en la interfaz al sacarse el último consumidor externo.
    // Adentro lo usan actualizar(), cambiarEstado() y el alta de credenciales.
    private Cliente obtenerPorId(Integer id) {
        return clienteRepository.findById(id)
                .orElseThrow(() -> new RecursoNoEncontradoException("Cliente no encontrado con id: " + id));
    }

    // Con la fila del socio bloqueada, para que un /refresh simultáneo no inserte un token que
    // revocarTodosDe no llegue a ver (ver ClienteRefreshTokenService.rotar).
    private Cliente obtenerParaCortarSesiones(Integer id) {
        return clienteRepository.findByIdParaActualizar(id)
                .orElseThrow(() -> new RecursoNoEncontradoException("Cliente no encontrado con id: " + id));
    }


    @Override
    @Transactional
    public Cliente crear(ClienteRequest request) {
        boolean tieneContrasena = request.getContrasena() != null && !request.getContrasena().isBlank();
        String email = normalizarEmail(request.getEmail());

        if (tieneContrasena && email == null) {
            // Con contraseña no se genera código de activación, y sin email tampoco puede
            // iniciar sesión: el socio quedaría con cuenta creada pero permanentemente bloqueada.
            throw new IllegalArgumentException(
                    "No se puede asignar una contraseña sin indicar un email para el cliente.");
        }
        if (tieneContrasena) {
            validarBytesContrasena(request.getContrasena());
        }

        if (email != null && clienteRepository.findByEmailIgnoreCase(email).isPresent()) {
            throw new IllegalArgumentException("Ya existe un cliente registrado con el email: " + email);
        }

        String documento = normalizarDocumento(request.getDocumento());
        clienteRepository.findByDocumento(documento).ifPresent(otro -> {
            throw new RecursoDuplicadoException(
                    "Ya existe un socio registrado con el documento " + documento + ".");
        });

        Cliente cliente = new Cliente();
        cliente.setNombre(request.getNombre());
        cliente.setApellido(request.getApellido());
        cliente.setTelefono(request.getTelefono());
        cliente.setDocumento(documento);
        cliente.setEmail(email);

        // Por regla de negocio, un cliente recién registrado siempre inicia INACTIVO hasta
        // que abone un pago. A diferencia de la versión vieja (que recibía la entidad
        // Cliente completa y tenía que anular "estado" e "id" a mano), ClienteRequest ni
        // siquiera tiene esos campos: no hay nada que pisar.
        cliente.setEstado(EstadoCliente.INACTIVO);

        if (tieneContrasena) {
            cliente.setContrasena(passwordEncoder.encode(request.getContrasena()));
        } else {
            // Sin credenciales todavía: el cliente las va a completar él mismo en
            // /registro, probando que es quien dice ser con este código de un solo uso.
            cliente.setCodigoActivacion(generarCodigoActivacionUnico());
        }

        return clienteRepository.save(cliente);
    }

    @Override
    @Transactional
    public ClienteResponse actualizar(Integer id, ClienteRequest request) {
        Cliente clienteExistente = obtenerPorId(id);

        // Solo datos de contacto. El email NO se edita acá a propósito: es la identidad
        // de login del socio en el portal, y cambiárselo desde el mostrador le sacaría el
        // acceso a su cuenta sin que se entere. La contraseña tampoco: la define el propio
        // socio en /registro. Ambos campos existen en ClienteRequest porque el alta sí los
        // usa, y acá se ignoran deliberadamente (ver el javadoc de ClienteRequest).
        // El documento SÍ se puede corregir, a diferencia del email: un documento mal
        // tipeado en el alta hay que poder arreglarlo, y el único que puede es el staff.
        String documento = normalizarDocumento(request.getDocumento());
        clienteRepository.findByDocumento(documento).ifPresent(otro -> {
            // Que el dueño del documento sea este mismo socio no es un conflicto: pasa en
            // cualquier edición donde el documento no se toca.
            if (!otro.getId().equals(clienteExistente.getId())) {
                throw new RecursoDuplicadoException(
                        "Ya existe otro socio registrado con el documento " + documento + ".");
            }
        });

        clienteExistente.setNombre(request.getNombre());
        clienteExistente.setApellido(request.getApellido());
        clienteExistente.setTelefono(request.getTelefono());
        clienteExistente.setDocumento(documento);

        Cliente guardado = clienteRepository.save(clienteExistente);
        return ClienteResponse.desde(guardado, ultimoPago(guardado.getId()));
    }

    @Override
    @Transactional
    public ClienteResponse cambiarEstado(Integer id, EstadoCliente nuevoEstado) {
        // Un socio se activa pagando, nunca con un cambio de estado a mano. Sin esto, este
        // endpoint es la puerta de atrás de las dos reglas de dinero de la Fase 1: que un
        // pago menor al precio del plan se rechaza, y que la activación solo ocurre si el
        // vencimiento calculado es futuro. Las dos se esquivaban con un clic.
        // Si alguna vez hace falta un socio de cortesía, eso es un pago de importe cero
        // contra un plan de cortesía -- que queda registrado y auditado -- y no un estado
        // que aparece sin que nadie sepa quién lo puso.
        // MOROSO tampoco: el sistema lo calcula solo, en las dos direcciones. Un pago
        // válido activa al socio, anular ese pago le recalcula el estado en el momento, y
        // el scheduler lo escala según los días vencidos. Escribirlo a mano es pisar un
        // cálculo que la próxima corrida puede contradecir. Lo único que hace falta decidir
        // a mano es "este socio ya no viene más".
        if (nuevoEstado != EstadoCliente.INACTIVO) {
            throw new IllegalArgumentException(
                    "El único estado que se puede fijar a mano es INACTIVO (inhabilitar al socio): "
                            + "ACTIVO lo determina un pago válido y MOROSO lo calcula el vencimiento.");
        }

        Cliente cliente = obtenerPorId(id);
        cliente.setEstado(nuevoEstado);
        Cliente guardado = clienteRepository.save(cliente);
        return ClienteResponse.desde(guardado, ultimoPago(guardado.getId()));
    }


    @Override
    @Transactional
    public Cliente registrarCredenciales(String codigoActivacion, String email, String contrasena) {
        validarBytesContrasena(contrasena);
        // El código se genera en mayúsculas, pero el socio lo tipea como le sale.
        String codigo = codigoActivacion.trim().toUpperCase(Locale.ROOT);
        String emailNormalizado = normalizarEmail(email);
        Cliente cliente = clienteRepository.findByCodigoActivacion(codigo)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Código de activación inválido o ya utilizado. Pedí uno nuevo en el gimnasio."));

        if (cliente.getContrasena() != null) {
            throw new IllegalArgumentException("Ya existe una cuenta registrada para este cliente. Iniciá sesión.");
        }

        // Que el email ya sea de ESTE socio (el staff se lo cargó en el alta) no es un
        // conflicto: antes se rechazaba, y ese socio no tenía forma de registrarse.
        clienteRepository.findByEmailIgnoreCase(emailNormalizado).ifPresent(otro -> {
            if (!otro.getId().equals(cliente.getId())) {
                throw new IllegalArgumentException(
                        "Ya existe un cliente registrado con el email: " + emailNormalizado);
            }
        });

        cliente.setEmail(emailNormalizado);
        cliente.setContrasena(passwordEncoder.encode(contrasena));
        // De un solo uso: una vez canjeado no debe volver a servir para reclamar la cuenta.
        cliente.setCodigoActivacion(null);
        return clienteRepository.save(cliente);
    }

    @Override
    @Transactional
    public ClienteResponse cambiarContrasenaPropia(Integer clienteId, String contrasenaActual, String nuevaContrasena) {
        validarBytesContrasena(nuevaContrasena);
        Cliente cliente = obtenerParaCortarSesiones(clienteId);

        if (cliente.getContrasena() == null || !passwordEncoder.matches(contrasenaActual, cliente.getContrasena())) {
            throw new IllegalArgumentException("La contraseña actual no es correcta.");
        }
        if (passwordEncoder.matches(nuevaContrasena, cliente.getContrasena())) {
            throw new IllegalArgumentException("La nueva contraseña tiene que ser distinta de la actual.");
        }

        cliente.setContrasena(passwordEncoder.encode(nuevaContrasena));
        cliente.setSesionesValidasDesde(Instant.now());
        Cliente guardado = clienteRepository.save(cliente);
        clienteRefreshTokenService.revocarTodosDe(clienteId);
        return ClienteResponse.desde(guardado, ultimoPago(guardado.getId()));
    }

    @Override
    @Transactional
    public Cliente resetearAcceso(Integer id) {
        Cliente cliente = obtenerParaCortarSesiones(id);
        cliente.setContrasena(null);
        cliente.setCodigoActivacion(generarCodigoActivacionUnico());
        cliente.setSesionesValidasDesde(Instant.now());
        Cliente guardado = clienteRepository.save(cliente);
        clienteRefreshTokenService.revocarTodosDe(id);
        return guardado;
    }

    /**
     * Deja el documento en su forma canónica: sin puntos, espacios ni guiones, y en
     * mayúsculas (los pasaportes llevan letras). Es lo que hace que la restricción de
     * unicidad sirva para algo: '12.345.678' y '12345678' son la misma persona, y sobre el
     * texto tal cual se escribió la base los aceptaría como dos socios distintos, que es
     * justo el problema que el documento viene a resolver.
     */
    private String normalizarDocumento(String documento) {
        String normalizado = documento == null ? "" : documento.replaceAll("[.\\-\\s]", "").toUpperCase();
        if (normalizado.length() < LARGO_MINIMO_DOCUMENTO) {
            throw new IllegalArgumentException(
                    "El documento es demasiado corto: necesita al menos " + LARGO_MINIMO_DOCUMENTO
                            + " caracteres sin contar puntos ni guiones.");
        }
        return normalizado;
    }

    /**
     * Email en su forma canónica: sin espacios alrededor y en minúsculas, o null si viene
     * vacío. El vacío importa: la columna es UNIQUE, y un "" guardado tal cual hacía que el
     * segundo socio dado de alta sin email rebotara con un 409. En minúsculas porque el
     * login lo compara, y "Juan@x.com" y "juan@x.com" son la misma casilla.
     */
    private String normalizarEmail(String email) {
        if (email == null || email.isBlank()) {
            return null;
        }
        return email.trim().toLowerCase(Locale.ROOT);
    }

    private String generarCodigoActivacionUnico() {
        String codigo;
        do {
            codigo = generarCodigoActivacion();
        } while (clienteRepository.existsByCodigoActivacion(codigo));
        return codigo;
    }

    private String generarCodigoActivacion() {
        StringBuilder codigo = new StringBuilder(LARGO_CODIGO_ACTIVACION);
        for (int i = 0; i < LARGO_CODIGO_ACTIVACION; i++) {
            codigo.append(ALFABETO_CODIGO_ACTIVACION.charAt(RANDOM.nextInt(ALFABETO_CODIGO_ACTIVACION.length())));
        }
        return codigo.toString();
    }

    @Override
    @Transactional(readOnly = true)
    public boolean autenticar(String email, String contrasena) {
        Cliente cliente = clienteRepository.findByEmailIgnoreCase(normalizarEmail(email)).orElse(null);
        // BCrypt corre SIEMPRE, también sin cuenta o sin contraseña cargada todavía: si se
        // salteara, el tiempo de respuesta delataría qué emails están registrados (ver
        // BCryptTiempoConstantePasswordEncoder, que devuelve false ante un hash nulo).
        return passwordEncoder.matches(contrasena, cliente == null ? null : cliente.getContrasena());
    }

    @Override
    @Transactional(readOnly = true)
    public Cliente buscarPorEmail(String email) {
        return clienteRepository.findByEmailIgnoreCase(normalizarEmail(email))
                .orElseThrow(() -> new RecursoNoEncontradoException("Cliente no encontrado con el email: " + email));
    }

    @Override
    @Transactional(readOnly = true)
    public PaginaResponse<ClienteResponse> obtenerTodosConVencimiento(EstadoCliente estado, Pageable pageable) {
        Page<Cliente> paginaClientes = estado == null
                ? clienteRepository.findAll(pageable)
                : clienteRepository.findByEstado(estado, pageable);

        Map<Integer, Pago> ultimoPagoPorCliente = mapearUltimosPagos(paginaClientes.getContent());

        return PaginaResponse.desde(paginaClientes,
                cliente -> ClienteResponse.desde(cliente, ultimoPagoPorCliente.get(cliente.getId())));
    }

    @Override
    @Transactional(readOnly = true)
    public ClienteResponse obtenerRespuestaPorId(Integer id) {
        Cliente cliente = obtenerPorId(id);
        return ClienteResponse.desde(cliente, ultimoPago(cliente.getId()));
    }

    @Override
    @Transactional(readOnly = true)
    public List<ClienteResponse> buscarPorNombreConVencimiento(String nombre) {
        // Vacío, el LIKE '%%' trae a TODOS los socios sin paginar. Para listar todo está
        // GET /clientes, que pagina.
        if (nombre == null || nombre.isBlank()) {
            throw new IllegalArgumentException("Escribí al menos una letra del nombre para buscar.");
        }
        List<Cliente> encontrados = clienteRepository.findByNombreContainingIgnoreCase(nombre.trim());
        Map<Integer, Pago> ultimoPagoPorCliente = mapearUltimosPagos(encontrados);
        return encontrados.stream()
                .map(cliente -> ClienteResponse.desde(cliente, ultimoPagoPorCliente.get(cliente.getId())))
                .toList();
    }

    private Map<Integer, Pago> mapearUltimosPagos(List<Cliente> clientes) {
        if (clientes.isEmpty()) {
            return Map.of();
        }
        List<Integer> ids = clientes.stream().map(Cliente::getId).toList();
        // Una sola consulta trae el último pago de los socios pedidos (con su plan vía JOIN FETCH),
        // evitando tanto el N+1 por socio como leer los pagos del padrón entero para una sola página.
        // Si un socio tiene dos pagos empatados en su fecha máxima (por ejemplo dos pases diarios
        // comprados el mismo día), la consulta devuelve ambos: el merge evita IllegalStateException.
        return pagoRepository.findUltimoPagoPorClientes(ids).stream()
                .collect(Collectors.toMap(
                        pago -> pago.getCliente().getId(),
                        pago -> pago,
                        (unPago, otroEmpatado) -> unPago));
    }

    private void validarBytesContrasena(String contrasena) {
        // @Size(max = 72) cuenta caracteres UTF-16, por lo que una clave con tildes o 'ñ' puede
        // tener <= 72 caracteres pero superar los 72 bytes UTF-8 y hacer que BCrypt falle con un
        // error interno en inglés.
        if (contrasena != null && contrasena.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES_CONTRASENA) {
            throw new IllegalArgumentException("La contraseña no puede superar los 72 bytes");
        }
    }

    // Último pago de UN solo cliente, del que salen su fecha de vencimiento y su plan
    // vigente: para lecturas o ediciones puntuales alcanza con la última fila de ese socio.
    private Pago ultimoPago(Integer clienteId) {
        return pagoRepository.findTopByClienteIdAndAnuladoFalseOrderByFechaVencimientoDesc(clienteId)
                .orElse(null);
    }
}
