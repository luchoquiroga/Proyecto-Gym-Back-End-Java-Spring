package com.gimnasio.api.controllers;

import com.gimnasio.api.dto.ClienteLoginRequest;
import com.gimnasio.api.dto.ClienteRegistroRequest;
import com.gimnasio.api.dto.LoginRequest;
import com.gimnasio.api.dto.PagoRequest;
import com.gimnasio.api.models.Cliente;
import com.gimnasio.api.models.Pago;
import com.gimnasio.api.models.Plan;
import com.gimnasio.api.models.Usuario;
import com.gimnasio.api.models.enums.EstadoCliente;
import com.gimnasio.api.repositories.ClienteRepository;
import com.gimnasio.api.repositories.PagoRepository;
import com.gimnasio.api.repositories.PlanRepository;
import com.gimnasio.api.repositories.UsuarioRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.LocalDate;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Tests de integración de /api/v1/pagos. Desde la Fase 7, <b>toda</b> lectura de pagos
 * es de ADMIN: el listado, el detalle y los pagos de un socio puntual. Ni GERENCIA
 * —que cobra pero no ve datos monetarios— ni el propio socio dueño pueden leerlos, y
 * varios tests de acá fijan ese 403 para que no se reabra sin querer. Registrar un pago
 * (POST) sigue permitido para ADMIN y GERENCIA; anularlo es solo de ADMIN.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class PagoControllerIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ClienteRepository clienteRepository;

    @Autowired
    private PagoRepository pagoRepository;

    @Autowired
    private PlanRepository planRepository;

    @Autowired
    private UsuarioRepository usuarioRepository;

    @Test
    @DisplayName("Un socio no puede ver sus propios pagos: toda lectura de pagos es de ADMIN")
    void obtenerPagosPorCliente_conTokenPropio_deberiaDevolver403() throws Exception {
        // El 403 es deliberado, no una regresion: el portal del socio muestra estado,
        // vencimiento y datos de contacto, no pagos (ARQUITECTURA-APPS.md 2.1). La rama de
        // ownership se cerro en la Fase 7 por ser superficie sin ningun consumidor. Si
        // algun dia el portal muestra comprobantes, se reabre con su propio test.
        Cliente cliente = crearClienteConPago("Laura", "Diaz", "555-P1", "laura.pago@test.com", "claveLaura123");
        String token = loguearComoCliente("laura.pago@test.com", "claveLaura123");

        mockMvc.perform(get("/api/v1/pagos/cliente/" + cliente.getId()).header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("Un socio tampoco puede leer el detalle de un pago suyo")
    void obtenerPagoPorId_conTokenPropio_deberiaDevolver403() throws Exception {
        Cliente cliente = crearClienteConPago("Yamila", "Ponce", "555-P15", "yamila.pago@test.com", "claveYamila123");
        Pago pago = pagoRepository.findByClienteId(cliente.getId()).get(0);
        String token = loguearComoCliente("yamila.pago@test.com", "claveYamila123");

        mockMvc.perform(get("/api/v1/pagos/" + pago.getId()).header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("La respuesta de un pago no expone quién lo cobró")
    void obtenerPagoPorId_conTokenAdmin_noDeberiaExponerRegistradoPor() throws Exception {
        // registrado_por es auditoria interna: existe para saber quien toco la caja, no para
        // mostrarse. Se chequea con token ADMIN porque ya es el unico que puede leer pagos.
        Cliente cliente = crearClienteConPago("Ivan", "Ponce", "555-P16", null, null);
        Pago pago = pagoRepository.findByClienteId(cliente.getId()).get(0);
        String tokenAdmin = loguearComoAdmin();

        mockMvc.perform(get("/api/v1/pagos/" + pago.getId()).header("Authorization", "Bearer " + tokenAdmin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.registradoPor").doesNotExist())
                .andExpect(jsonPath("$.cliente.id").value(cliente.getId()))
                .andExpect(jsonPath("$.plan").exists());
    }

    @Test
    @DisplayName("Un token de Cliente no puede ver los pagos de otro cliente")
    void obtenerPagosPorCliente_conTokenDeOtroCliente_deberiaDevolver403() throws Exception {
        Cliente otroCliente = crearClienteConPago("Marta", "Ruiz", "555-P2", null, null);
        crearClienteConPago("Pedro", "Lima", "555-P3", "pedro.pago@test.com", "clavePedro123");
        String token = loguearComoCliente("pedro.pago@test.com", "clavePedro123");

        mockMvc.perform(get("/api/v1/pagos/cliente/" + otroCliente.getId()).header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("Un token de Cliente no puede listar todos los pagos (listado completo es solo staff)")
    void listarPagos_conTokenDeCliente_deberiaDevolver403() throws Exception {
        crearClienteConPago("Sofia", "Cruz", "555-P4", "sofia.pago@test.com", "claveSofia123");
        String token = loguearComoCliente("sofia.pago@test.com", "claveSofia123");

        mockMvc.perform(get("/api/v1/pagos").header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden());
    }


    @Test
    @DisplayName("El listado de pagos devuelve la forma paginada, no un array suelto")
    void listarPagos_conTokenAdmin_deberiaDevolverFormaPaginada() throws Exception {
        crearClienteConPago("Renata", "Luna", "555-P14", null, null);
        String tokenAdmin = loguearComoAdmin();

        mockMvc.perform(get("/api/v1/pagos").header("Authorization", "Bearer " + tokenAdmin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.contenido").isArray())
                .andExpect(jsonPath("$.pagina").value(0))
                .andExpect(jsonPath("$.tamanio").exists())
                .andExpect(jsonPath("$.totalElementos").exists())
                .andExpect(jsonPath("$.totalPaginas").exists());
    }

    @Test
    @DisplayName("Un token GERENCIA no puede listar todos los pagos: no ve datos monetarios")
    void listarPagos_conTokenGerencia_deberiaDevolver403() throws Exception {
        crearClienteConPago("Rocio", "Paez", "555-P9", null, null);
        String tokenGerencia = loguearComoGerencia();

        mockMvc.perform(get("/api/v1/pagos").header("Authorization", "Bearer " + tokenGerencia))
                .andExpect(status().isForbidden());
    }


    @Test
    @DisplayName("Un token GERENCIA no puede ver un pago puntual por id")
    void obtenerPagoPorId_conTokenGerencia_deberiaDevolver403() throws Exception {
        Cliente cliente = crearClienteConPago("Celia", "Nunez", "555-P11", null, null);
        Pago pago = pagoRepository.findAll().stream()
                .filter(p -> p.getCliente().getId().equals(cliente.getId()))
                .findFirst().orElseThrow();
        String tokenGerencia = loguearComoGerencia();

        mockMvc.perform(get("/api/v1/pagos/" + pago.getId()).header("Authorization", "Bearer " + tokenGerencia))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("Un token GERENCIA no puede ver los pagos de un cliente")
    void obtenerPagosPorCliente_conTokenGerencia_deberiaDevolver403() throws Exception {
        Cliente cliente = crearClienteConPago("Dario", "Ibarra", "555-P12", null, null);
        String tokenGerencia = loguearComoGerencia();

        mockMvc.perform(get("/api/v1/pagos/cliente/" + cliente.getId()).header("Authorization", "Bearer " + tokenGerencia))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("Un token GERENCIA sigue pudiendo registrar un pago: cobrar no es lectura")
    void registrarPago_conTokenGerencia_deberiaDevolver201() throws Exception {
        Cliente cliente = crearClienteConPago("Wanda", "Coria", "555-P13", null, null);
        Plan plan = planRepository.findAll().getFirst();
        String tokenGerencia = loguearComoGerencia();

        mockMvc.perform(post("/api/v1/pagos")
                        .header("Authorization", "Bearer " + tokenGerencia)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new PagoRequest(cliente.getId(), plan.getId(), plan.getPrecio(), LocalDate.now()))))
                .andExpect(status().isCreated());
    }

    @Test
    @DisplayName("Registrar un pago guarda qué usuario de staff lo cobró, tomado del token")
    void registrarPago_deberiaGuardarElAutorDelCobro() throws Exception {
        Cliente cliente = crearClienteConPago("Nadia", "Sosa", "555-P6", null, null);
        Plan plan = planRepository.findAll().getFirst();
        String tokenAdmin = loguearComoAdmin();

        MvcResult resultado = mockMvc.perform(post("/api/v1/pagos")
                        .header("Authorization", "Bearer " + tokenAdmin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new PagoRequest(cliente.getId(), plan.getId(), plan.getPrecio(), LocalDate.now()))))
                .andExpect(status().isCreated())
                // El autor es dato de auditoría interno: no viaja en la respuesta, que el
                // propio Cliente dueño del pago puede leer por GET /pagos/{id}.
                .andExpect(jsonPath("$.registradoPor").doesNotExist())
                .andReturn();

        Integer pagoId = objectMapper.readTree(resultado.getResponse().getContentAsString()).get("id").asInt();
        Usuario admin = usuarioRepository.findByNombre("admin").orElseThrow();

        Pago guardado = pagoRepository.findById(pagoId).orElseThrow();
        assertEquals(admin.getId(), guardado.getRegistradoPor().getId());
    }

    @Test
    @DisplayName("Un pago menor al precio del plan se rechaza con 400 y no se registra")
    void registrarPago_conMontoInsuficiente_deberiaDevolver400() throws Exception {
        Cliente cliente = crearClienteConPago("Ivan", "Rojas", "555-P7", null, null);
        Plan plan = planRepository.findAll().getFirst();
        String tokenAdmin = loguearComoAdmin();
        long pagosAntes = pagoRepository.count();

        mockMvc.perform(post("/api/v1/pagos")
                        .header("Authorization", "Bearer " + tokenAdmin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new PagoRequest(cliente.getId(), plan.getId(), new BigDecimal("1"), LocalDate.now()))))
                .andExpect(status().isBadRequest());

        assertEquals(pagosAntes, pagoRepository.count());
    }

    @Test
    @DisplayName("Un Cliente no puede registrar pagos: cobrar es operación de staff")
    void registrarPago_conTokenDeCliente_deberiaDevolver403() throws Exception {
        Cliente cliente = crearClienteConPago("Elsa", "Mora", "555-P8", "elsa.pago@test.com", "claveElsa123");
        Plan plan = planRepository.findAll().getFirst();
        String token = loguearComoCliente("elsa.pago@test.com", "claveElsa123");

        mockMvc.perform(post("/api/v1/pagos")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new PagoRequest(cliente.getId(), plan.getId(), plan.getPrecio(), LocalDate.now()))))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("El listado de pagos acepta un rango de fechas de cobro")
    void listarPagos_conRangoDeFechas_deberiaFiltrar() throws Exception {
        crearClienteConPago("Ivo", "Ramos", "555-P20", null, null);
        String tokenAdmin = loguearComoAdmin();
        String hoy = LocalDate.now().toString();

        // Una ventana que no incluye hoy no puede traer el pago recién creado. Se usa una
        // fecha lejana en el futuro para que el resultado no dependa de qué haya en la base.
        mockMvc.perform(get("/api/v1/pagos")
                        .header("Authorization", "Bearer " + tokenAdmin)
                        .param("desde", "2099-01-01")
                        .param("hasta", "2099-12-31"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElementos").value(0));

        mockMvc.perform(get("/api/v1/pagos")
                        .header("Authorization", "Bearer " + tokenAdmin)
                        .param("desde", hoy)
                        .param("hasta", hoy))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.contenido[0].fechaPago").value(hoy));
    }

    @Test
    @DisplayName("Un rango de fechas al revés devuelve 400, no una página vacía")
    void listarPagos_conDesdePosteriorAHasta_deberiaDevolver400() throws Exception {
        String tokenAdmin = loguearComoAdmin();

        // Una página vacía haría creer que no hubo cobros en ese período, cuando en realidad
        // el filtro está mal escrito.
        mockMvc.perform(get("/api/v1/pagos")
                        .header("Authorization", "Bearer " + tokenAdmin)
                        .param("desde", "2026-12-31")
                        .param("hasta", "2026-01-01"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("El socio expone el plan de su último pago, sin el precio")
    void obtenerCliente_conPago_deberiaTraerElPlanVigente() throws Exception {
        Cliente cliente = crearClienteConPago("Delia", "Cruz", "555-P21", null, null);
        String tokenAdmin = loguearComoAdmin();

        mockMvc.perform(get("/api/v1/clientes/" + cliente.getId())
                        .header("Authorization", "Bearer " + tokenAdmin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.planVigente.id").isNumber())
                .andExpect(jsonPath("$.planVigente.nombre").isNotEmpty())
                // El portal del socio lee esto: no tiene por qué recibir el precio del plan.
                .andExpect(jsonPath("$.planVigente.precio").doesNotExist())
                .andExpect(jsonPath("$.fechaVencimiento").isNotEmpty());
    }

    @Test
    @DisplayName("Un socio sin pagos no tiene plan vigente ni vencimiento")
    void obtenerCliente_sinPagos_deberiaTraerPlanVigenteNulo() throws Exception {
        Cliente cliente = clienteRepository.save(
                new Cliente(null, "Elsa", "Mota", "555-P22", "555-P22", null, null, EstadoCliente.INACTIVO, null));
        String tokenAdmin = loguearComoAdmin();

        mockMvc.perform(get("/api/v1/clientes/" + cliente.getId())
                        .header("Authorization", "Bearer " + tokenAdmin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.planVigente").doesNotExist())
                .andExpect(jsonPath("$.fechaVencimiento").doesNotExist());
    }

    @Test
    @DisplayName("Anular un pago lo marca pero no lo borra, y sigue apareciendo en el listado")
    void anularPago_conTokenAdmin_deberiaMarcarloSinBorrarlo() throws Exception {
        Cliente cliente = crearClienteConPago("Tomas", "Vera", "555-P30", null, null);
        Integer idPago = pagoRepository.findByClienteId(cliente.getId()).get(0).getId();
        String tokenAdmin = loguearComoAdmin();

        mockMvc.perform(post("/api/v1/pagos/" + idPago + "/anulacion")
                        .header("Authorization", "Bearer " + tokenAdmin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(motivo("Cargado dos veces por error")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.anulado").value(true));

        // La fila se conserva: esconder o borrar el pago anulado seria volver al borrado
        // por la ventana, que es justo lo que la anulacion evita.
        Pago enLaBase = pagoRepository.findById(idPago).orElseThrow();
        assertTrue(enLaBase.isAnulado());
        assertEquals("Cargado dos veces por error", enLaBase.getMotivoAnulacion());
        assertNotNull(enLaBase.getFechaAnulacion());
        assertEquals("admin", enLaBase.getAnuladoPor().getNombre());

        mockMvc.perform(get("/api/v1/pagos")
                        .header("Authorization", "Bearer " + tokenAdmin)
                        .param("desde", LocalDate.now().toString())
                        .param("hasta", LocalDate.now().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.contenido[?(@.id == " + idPago + ")].anulado").value(true));
    }

    @Test
    @DisplayName("GERENCIA no puede anular un pago: cobra, pero no toca la caja ya registrada")
    void anularPago_conTokenGerencia_deberiaDevolver403() throws Exception {
        Cliente cliente = crearClienteConPago("Nadia", "Rojas", "555-P31", null, null);
        Integer idPago = pagoRepository.findByClienteId(cliente.getId()).get(0).getId();
        String tokenGerencia = loguearComoGerencia();

        mockMvc.perform(post("/api/v1/pagos/" + idPago + "/anulacion")
                        .header("Authorization", "Bearer " + tokenGerencia)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(motivo("me equivoque")))
                .andExpect(status().isForbidden());

        assertFalse(pagoRepository.findById(idPago).orElseThrow().isAnulado());
    }

    @Test
    @DisplayName("Anular un pago ya anulado devuelve 400 y no pisa el motivo original")
    void anularPago_dosVeces_deberiaDevolver400() throws Exception {
        Cliente cliente = crearClienteConPago("Ciro", "Vega", "555-P32", null, null);
        Integer idPago = pagoRepository.findByClienteId(cliente.getId()).get(0).getId();
        String tokenAdmin = loguearComoAdmin();

        mockMvc.perform(post("/api/v1/pagos/" + idPago + "/anulacion")
                        .header("Authorization", "Bearer " + tokenAdmin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(motivo("motivo original")))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/v1/pagos/" + idPago + "/anulacion")
                        .header("Authorization", "Bearer " + tokenAdmin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(motivo("segundo intento")))
                .andExpect(status().isBadRequest());

        assertEquals("motivo original", pagoRepository.findById(idPago).orElseThrow().getMotivoAnulacion());
    }

    @Test
    @DisplayName("Anular sin motivo devuelve 400: un pago anulado sin explicacion no es auditoria")
    void anularPago_sinMotivo_deberiaDevolver400() throws Exception {
        Cliente cliente = crearClienteConPago("Sol", "Ibarra", "555-P33", null, null);
        Integer idPago = pagoRepository.findByClienteId(cliente.getId()).get(0).getId();
        String tokenAdmin = loguearComoAdmin();

        mockMvc.perform(post("/api/v1/pagos/" + idPago + "/anulacion")
                        .header("Authorization", "Bearer " + tokenAdmin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(motivo("   ")))
                .andExpect(status().isBadRequest());

        assertFalse(pagoRepository.findById(idPago).orElseThrow().isAnulado());
    }

    @Test
    @DisplayName("Un pago anulado deja de sumar a las ganancias del mes")
    void anularPago_deberiaDescontarDeLasGananciasDelMes() throws Exception {
        Cliente cliente = crearClienteConPago("Gaston", "Mora", "555-P34", null, null);
        Pago pago = pagoRepository.findByClienteId(cliente.getId()).get(0);
        String tokenAdmin = loguearComoAdmin();

        double totalAntes = gananciasDelMes(tokenAdmin);

        mockMvc.perform(post("/api/v1/pagos/" + pago.getId() + "/anulacion")
                        .header("Authorization", "Bearer " + tokenAdmin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(motivo("cobro duplicado")))
                .andExpect(status().isOk());

        // Si el total no baja, el desglose del mes y el numero del dashboard dejan de
        // coincidir y nadie puede saber cual de los dos miente.
        assertEquals(totalAntes - pago.getMontoAbonado().doubleValue(), gananciasDelMes(tokenAdmin), 0.001);
    }

    @Test
    @DisplayName("Anular el ultimo pago devuelve el vencimiento del socio al pago anterior")
    void anularUltimoPago_deberiaDevolverElVencimientoAlPagoAnterior() throws Exception {
        Cliente cliente = crearClienteConPago("Lara", "Diaz", "555-P35", null, null);
        Plan plan = planRepository.findAll().get(0);

        // Un segundo pago, mas nuevo, que es el que define el vencimiento vigente.
        LocalDate vencimientoViejo = pagoRepository.findByClienteId(cliente.getId()).get(0).getFechaVencimiento();
        Pago pagoNuevo = new Pago();
        pagoNuevo.setCliente(cliente);
        pagoNuevo.setPlan(plan);
        pagoNuevo.setMontoAbonado(plan.getPrecio());
        pagoNuevo.setFechaPago(LocalDate.now());
        pagoNuevo.setFechaVencimiento(vencimientoViejo.plusDays(30));
        pagoNuevo = pagoRepository.save(pagoNuevo);

        String tokenAdmin = loguearComoAdmin();

        mockMvc.perform(post("/api/v1/pagos/" + pagoNuevo.getId() + "/anulacion")
                        .header("Authorization", "Bearer " + tokenAdmin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(motivo("se cargo al socio equivocado")))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/clientes/" + cliente.getId())
                        .header("Authorization", "Bearer " + tokenAdmin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fechaVencimiento").value(vencimientoViejo.toString()));
    }

    @Test
    @DisplayName("Anular el unico pago de un socio lo saca de ACTIVO en el momento, sin esperar al scheduler")
    void anularElUnicoPago_deberiaRecalcularElEstadoDelSocio() throws Exception {
        Cliente cliente = crearClienteConPago("Bruno", "Lopez", "555-P36", null, null);
        Integer idPago = pagoRepository.findByClienteId(cliente.getId()).get(0).getId();
        String tokenAdmin = loguearComoAdmin();

        assertEquals(EstadoCliente.ACTIVO, clienteRepository.findById(cliente.getId()).orElseThrow().getEstado());

        mockMvc.perform(post("/api/v1/pagos/" + idPago + "/anulacion")
                        .header("Authorization", "Bearer " + tokenAdmin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(motivo("nunca pago")))
                .andExpect(status().isOk());

        // Sin el recalculo, el socio quedaba ACTIVO apoyado en un pago que ya no cuenta,
        // y el scheduler no lo iba a corregir hasta la proxima corrida diaria.
        assertEquals(EstadoCliente.INACTIVO, clienteRepository.findById(cliente.getId()).orElseThrow().getEstado());
    }

    @Test
    @DisplayName("Un cobro anticipado arranca cuando termina el período vigente, no el día del cobro")
    void registrarPago_conPeriodoVigente_deberiaEncadenarse() throws Exception {
        Cliente cliente = crearClienteConPago("Carla", "Ruiz", "555-P40", null, null);
        Plan plan = planRepository.findAll().getFirst();
        LocalDate vencimientoVigente = pagoRepository.findByClienteId(cliente.getId()).getFirst().getFechaVencimiento();
        LocalDate hoy = LocalDate.now();

        Integer pagoId = cobrar(cliente, plan, hoy);

        Pago guardado = pagoRepository.findById(pagoId).orElseThrow();
        assertEquals(hoy, guardado.getFechaPago());
        assertEquals(vencimientoVigente.plusDays(plan.getDuracion()), guardado.getFechaVencimiento());
    }

    @Test
    @DisplayName("Un pago retroactivo no se encadena a una cobertura que en su fecha todavía no existía")
    void registrarPago_retroactivo_noDeberiaEncadenarse() throws Exception {
        // Esto vive en la consulta (fechaPago <=), así que solo se puede probar contra la base.
        Cliente cliente = crearClienteConPago("Tomas", "Vera", "555-P41", null, null);
        Plan plan = planRepository.findAll().getFirst();
        LocalDate haceDosMeses = LocalDate.now().minusDays(60);

        Integer pagoId = cobrar(cliente, plan, haceDosMeses);

        Pago guardado = pagoRepository.findById(pagoId).orElseThrow();
        assertEquals(haceDosMeses.plusDays(plan.getDuracion()), guardado.getFechaVencimiento());
    }

    @Test
    @DisplayName("No se puede anular un pago que tiene otro encadenado después; primero se anula ese")
    void anularPago_conOtroEncadenado_deberiaDevolver400() throws Exception {
        Cliente cliente = crearClienteConPago("Ines", "Paz", "555-P42", null, null);
        Plan plan = planRepository.findAll().getFirst();
        Integer primero = pagoRepository.findByClienteId(cliente.getId()).getFirst().getId();
        Integer encadenado = cobrar(cliente, plan, LocalDate.now());
        String tokenAdmin = loguearComoAdmin();

        mockMvc.perform(post("/api/v1/pagos/" + primero + "/anulacion")
                        .header("Authorization", "Bearer " + tokenAdmin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(motivo("monto equivocado")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.mensaje").value("No se puede anular el pago " + primero
                        + ": el pago " + encadenado + " se cobró durante su período y puede estar encadenado a él."
                        + " Anulá primero ese pago."));

        assertFalse(pagoRepository.findById(primero).orElseThrow().isAnulado());

        // En el orden correcto sí se puede: primero el encadenado, después el original.
        for (Integer id : new Integer[]{encadenado, primero}) {
            mockMvc.perform(post("/api/v1/pagos/" + id + "/anulacion")
                            .header("Authorization", "Bearer " + tokenAdmin)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(motivo("monto equivocado")))
                    .andExpect(status().isOk());
        }
    }

    @Test
    @DisplayName("Anular un pago encadenado deja ACTIVO al socio si el pago anterior sigue vigente")
    void anularPagoEncadenado_conOtroPagoVigente_deberiaSeguirActivo() throws Exception {
        // Reproduce lo que encontró el front: cobrar, cobrar otro mes (se encadena) y anular
        // el segundo. El vencimiento vuelve al del primero, que sigue vigente, así que el
        // socio tiene que quedar ACTIVO.
        Cliente cliente = clienteRepository.save(
                new Cliente(null, "Olga", "Rey", "555-P43", "555P43", null, null, EstadoCliente.INACTIVO, null));
        Plan plan = planRepository.findAll().getFirst();
        LocalDate hoy = LocalDate.now();

        Integer primero = cobrar(cliente, plan, hoy);
        Integer encadenado = cobrar(cliente, plan, hoy);
        assertEquals(EstadoCliente.ACTIVO, clienteRepository.findById(cliente.getId()).orElseThrow().getEstado());

        mockMvc.perform(post("/api/v1/pagos/" + encadenado + "/anulacion")
                        .header("Authorization", "Bearer " + loguearComoAdmin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(motivo("cobrado dos veces")))
                .andExpect(status().isOk());

        LocalDate vencimientoDelPrimero = pagoRepository.findById(primero).orElseThrow().getFechaVencimiento();
        mockMvc.perform(get("/api/v1/clientes/" + cliente.getId())
                        .header("Authorization", "Bearer " + loguearComoAdmin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fechaVencimiento").value(vencimientoDelPrimero.toString()))
                .andExpect(jsonPath("$.estado").value("ACTIVO"));
    }

    /** Registra un pago por la API, como ADMIN, y devuelve su id. */
    private Integer cobrar(Cliente cliente, Plan plan, LocalDate fechaPago) throws Exception {
        MvcResult resultado = mockMvc.perform(post("/api/v1/pagos")
                        .header("Authorization", "Bearer " + loguearComoAdmin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new PagoRequest(cliente.getId(), plan.getId(), plan.getPrecio(), fechaPago))))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(resultado.getResponse().getContentAsString()).get("id").asInt();
    }

    /** Cuerpo JSON de una anulacion. */
    private String motivo(String texto) {
        return "{\"motivo\":\"" + texto + "\"}";
    }

    private double gananciasDelMes(String tokenAdmin) throws Exception {
        MvcResult resultado = mockMvc.perform(get("/api/v1/dashboard/ganancias-mensuales")
                        .header("Authorization", "Bearer " + tokenAdmin))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(resultado.getResponse().getContentAsString())
                .get("totalGanancias").asDouble();
    }

    private Cliente crearClienteConPago(String nombre, String apellido, String telefono,
                                         String email, String contrasena) throws Exception {
        // El teléfono ya es único por test y cabe en el VARCHAR(10) de codigo_activacion,
        // así que sirve como código de activación de prueba sin riesgo de colisión.
        Cliente cliente = clienteRepository.save(
                new Cliente(null, nombre, apellido, telefono, telefono, null, null, EstadoCliente.ACTIVO, telefono));

        if (email != null) {
            mockMvc.perform(post("/api/v1/clientes/registro")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    new ClienteRegistroRequest(telefono, email, contrasena))))
                    .andExpect(status().isOk());
        }

        Plan plan = planRepository.findAll().stream().findFirst()
                .orElseThrow(() -> new IllegalStateException("No hay planes sembrados por DataInitializer"));

        Pago pago = new Pago();
        pago.setCliente(cliente);
        pago.setPlan(plan);
        pago.setMontoAbonado(plan.getPrecio());
        pago.setFechaPago(LocalDate.now());
        pago.setFechaVencimiento(LocalDate.now().plusDays(plan.getDuracion()));
        pagoRepository.save(pago);

        return cliente;
    }

    private String loguearComoCliente(String email, String contrasena) throws Exception {
        MvcResult resultado = mockMvc.perform(post("/api/v1/clientes/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new ClienteLoginRequest(email, contrasena))))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(resultado.getResponse().getContentAsString()).get("accessToken").asText();
    }

    private String loguearComoAdmin() throws Exception {
        MvcResult resultado = mockMvc.perform(post("/api/v1/usuarios/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new LoginRequest("admin", "admin123456789"))))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(resultado.getResponse().getContentAsString()).get("accessToken").asText();
    }

    @Test
    @DisplayName("Un GERENCIA no accede a los pagos del socio cuyo id coincide con su propio id de usuario")
    void obtenerPagosPorCliente_conIdDeClienteIgualAlIdDeUsuarioGerencia_deberiaDevolver403() throws Exception {
        // Regresión: `usuarios` y `clientes` son tablas distintas con secuencias de id
        // independientes, así que el id de un usuario de staff coincide con el de algún
        // socio todo el tiempo. Si el chequeo de ownership comparara ids sin mirar el
        // rol, ese GERENCIA leería los pagos de ese socio.
        String tokenGerencia = loguearComoGerencia();
        Usuario gerencia = usuarioRepository.findByNombre("gerencia.pagos").orElseThrow();

        mockMvc.perform(get("/api/v1/pagos/cliente/" + gerencia.getId())
                        .header("Authorization", "Bearer " + tokenGerencia))
                .andExpect(status().isForbidden());
    }

    private String loguearComoGerencia() throws Exception {
        // No hay un usuario GERENCIA sembrado: lo crea un ADMIN, como en la vida real
        // (solo ADMIN puede dar de alta cuentas de staff, ver SecurityConfig).
        String tokenAdmin = loguearComoAdmin();
        mockMvc.perform(post("/api/v1/usuarios")
                        .header("Authorization", "Bearer " + tokenAdmin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nombre\":\"gerencia.pagos\",\"contrasena\":\"claveGerencia123\",\"rol\":\"GERENCIA\"}"))
                .andExpect(status().isCreated());

        MvcResult resultado = mockMvc.perform(post("/api/v1/usuarios/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new LoginRequest("gerencia.pagos", "claveGerencia123"))))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(resultado.getResponse().getContentAsString()).get("accessToken").asText();
    }

    @Test
    @DisplayName("Ordenar los pagos por un campo que no existe devuelve 400 nombrando el campo")
    void listarPagos_conSortInexistente_deberiaDevolver400() throws Exception {
        mockMvc.perform(get("/api/v1/pagos").param("sort", "noExiste,asc")
                        .header("Authorization", "Bearer " + loguearComoAdmin()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.mensaje").value("No se puede ordenar por 'noExiste'"));
    }

    @Test
    @DisplayName("El sort inexistente tambien da 400 cuando el listado va filtrado por fechas")
    void listarPagosPorFechas_conSortInexistente_deberiaDevolver400() throws Exception {
        mockMvc.perform(get("/api/v1/pagos").param("desde", "2026-01-01").param("hasta", "2026-01-31")
                        .param("sort", "noExiste,asc")
                        .header("Authorization", "Bearer " + loguearComoAdmin()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.mensaje").value("No se puede ordenar por 'noExiste'"));
    }

    @Test
    @DisplayName("El listado de pagos permite ordenar por cliente.apellido y cliente.nombre")
    void listarPagos_conSortPorNombreYApellidoDeCliente_deberiaDevolver200() throws Exception {
        crearClienteConPago("Zoe", "Alvarez", "555-PS1", null, null);
        crearClienteConPago("Ana", "Zarza", "555-PS2", null, null);
        String tokenAdmin = loguearComoAdmin();

        mockMvc.perform(get("/api/v1/pagos").param("sort", "cliente.apellido,asc")
                        .header("Authorization", "Bearer " + tokenAdmin))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/pagos").param("sort", "cliente.nombre,asc")
                        .header("Authorization", "Bearer " + tokenAdmin))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("Ordenar pagos por un campo real de la entidad pero fuera de la lista blanca devuelve 400")
    void listarPagos_conSortPorCampoNoPermitido_deberiaDevolver400() throws Exception {
        String tokenAdmin = loguearComoAdmin();

        mockMvc.perform(get("/api/v1/pagos").param("sort", "registradoPor.contrasena,asc")
                        .header("Authorization", "Bearer " + tokenAdmin))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.mensaje").value("No se puede ordenar por 'registradoPor.contrasena'"));

        mockMvc.perform(get("/api/v1/pagos").param("sort", "motivoAnulacion,asc")
                        .header("Authorization", "Bearer " + tokenAdmin))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.mensaje").value("No se puede ordenar por 'motivoAnulacion'"));
    }
}
