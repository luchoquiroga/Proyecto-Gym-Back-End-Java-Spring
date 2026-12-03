package com.gimnasio.api.controllers;

import com.gimnasio.api.dto.CambioContrasenaRequest;
import com.gimnasio.api.dto.ClienteLoginRequest;
import com.gimnasio.api.dto.ClienteRegistroRequest;
import com.gimnasio.api.dto.LoginRequest;
import com.gimnasio.api.models.Cliente;
import com.gimnasio.api.models.Pago;
import com.gimnasio.api.models.Plan;
import com.gimnasio.api.models.enums.EstadoCliente;
import com.gimnasio.api.repositories.ClienteRepository;
import com.gimnasio.api.repositories.PagoRepository;
import com.gimnasio.api.repositories.PlanRepository;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Tests de integración del flujo de auto-registro y autenticación de doble token
 * para Cliente (registro, login, refresh, logout), corriendo contra la base real
 * gimnasio_test. Cada test corre dentro de una transacción que se revierte al
 * final, por lo que no ensucia la base entre corridas.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class ClienteControllerIntegrationTest {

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
    private PasswordEncoder passwordEncoder;

    @Test
    @DisplayName("Registro con un código de activación inexistente debe devolver 400")
    void registro_conCodigoInexistente_deberiaDevolver400() throws Exception {
        ClienteRegistroRequest request = new ClienteRegistroRequest(
                "NOEXISTE1", "nadie@test.com", "clave123");

        mockMvc.perform(post("/api/v1/clientes/registro")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.mensaje").value(
                        "Código de activación inválido o ya utilizado. Pedí uno nuevo en el gimnasio."));
    }

    @Test
    @DisplayName("Registro con email mal formado debe devolver 400 por validación, no llegar al service")
    void registro_conEmailMalFormado_deberiaDevolver400() throws Exception {
        ClienteRegistroRequest request = new ClienteRegistroRequest(
                "CUALQUIERA", "esto-no-es-un-email", "clave123");

        mockMvc.perform(post("/api/v1/clientes/registro")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.errores.email").isNotEmpty());
    }

    @Test
    @DisplayName("Registro con contraseña de menos de 8 caracteres debe devolver 400 por validación")
    void registro_conContrasenaCorta_deberiaDevolver400() throws Exception {
        ClienteRegistroRequest request = new ClienteRegistroRequest("CUALQUIERA", "corta@test.com", "a");

        mockMvc.perform(post("/api/v1/clientes/registro")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errores.contrasena").value("La contraseña debe tener entre 8 y 72 caracteres"));
    }

    @Test
    @DisplayName("Registro exitoso completa email, hashea la contraseña y anula el código usado")
    void registro_conCodigoValido_deberiaCompletarPerfil() throws Exception {
        Cliente cliente = clienteRepository.save(
                new Cliente(null, "Laura", "Fernandez", "555-C2", "555-C2", null, null, EstadoCliente.INACTIVO, "CODIGO-C2"));

        ClienteRegistroRequest request = new ClienteRegistroRequest(
                "CODIGO-C2", "laura@test.com", "claveLaura123");

        mockMvc.perform(post("/api/v1/clientes/registro")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mensaje").value("Registro completado, ya podés iniciar sesión"));

        Cliente actualizado = clienteRepository.findById(cliente.getId()).orElseThrow();
        assertEquals("laura@test.com", actualizado.getEmail());
        assertNotEquals("claveLaura123", actualizado.getContrasena());
        assertTrue(passwordEncoder.matches("claveLaura123", actualizado.getContrasena()));
        assertNull(actualizado.getCodigoActivacion());
    }

    @Test
    @DisplayName("Reusar un código de activación ya canjeado debe devolver 400 (es de un solo uso)")
    void registro_conCodigoYaCanjeado_deberiaDevolver400() throws Exception {
        clienteRepository.save(new Cliente(null, "Marta", "Diaz", "555-C3", "555-C3",
                "marta@test.com", passwordEncoder.encode("claveVieja"), EstadoCliente.INACTIVO, null));

        ClienteRegistroRequest request = new ClienteRegistroRequest(
                "CUALQUIERA", "otro@test.com", "claveNueva");

        mockMvc.perform(post("/api/v1/clientes/registro")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.mensaje").value(
                        "Código de activación inválido o ya utilizado. Pedí uno nuevo en el gimnasio."));
    }

    @Test
    @DisplayName("Registro con email ya usado por otro cliente debe devolver 400")
    void registro_conEmailDuplicado_deberiaDevolver400() throws Exception {
        clienteRepository.save(new Cliente(null, "Existente", "Usuario", "555-C4", "555-C4",
                "ocupado@test.com", passwordEncoder.encode("clave"), EstadoCliente.ACTIVO, null));
        clienteRepository.save(
                new Cliente(null, "Nuevo", "Cliente", "555-C5", "555-C5", null, null, EstadoCliente.INACTIVO, "CODIGO-C5"));

        ClienteRegistroRequest request = new ClienteRegistroRequest(
                "CODIGO-C5", "ocupado@test.com", "claveNueva");

        mockMvc.perform(post("/api/v1/clientes/registro")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.mensaje").value(
                        "Ya existe un cliente registrado con el email: ocupado@test.com"));
    }

    @Test
    @DisplayName("Login exitoso devuelve access token, datos del cliente y cookie clienteRefreshToken HttpOnly")
    void login_conCredencialesCorrectas_deberiaDevolverTokensYCookie() throws Exception {
        registrarCliente("Sofia", "Ramirez", "555-C6", "sofia@test.com", "claveSofia123");

        MvcResult resultado = mockMvc.perform(post("/api/v1/clientes/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new ClienteLoginRequest("sofia@test.com", "claveSofia123"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mensaje").value("Inicio de sesión exitoso"))
                .andExpect(jsonPath("$.accessToken").isNotEmpty())
                .andExpect(jsonPath("$.cliente.email").value("sofia@test.com"))
                .andReturn();

        Cookie cookie = resultado.getResponse().getCookie("clienteRefreshToken");
        assertNotNull(cookie);
        assertTrue(cookie.isHttpOnly());
    }

    @Test
    @DisplayName("Login con credenciales incorrectas devuelve 401 con MensajeResponse (a diferencia del Map crudo de UsuarioController)")
    void login_conCredencialesIncorrectas_deberiaDevolver401ConMensajeResponse() throws Exception {
        registrarCliente("Bruno", "Lopez", "555-C7", "bruno@test.com", "claveBruno123");

        mockMvc.perform(post("/api/v1/clientes/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new ClienteLoginRequest("bruno@test.com", "claveIncorrecta"))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.mensaje").value("Credenciales incorrectas"))
                .andExpect(jsonPath("$.status").doesNotExist());
    }

    @Test
    @DisplayName("Refresh con cookie válida rota los tokens, y la cookie vieja deja de servir")
    void refresh_conCookieValida_deberiaRotarYLuegoInvalidarLaVieja() throws Exception {
        registrarCliente("Carla", "Nunez", "555-C8", "carla@test.com", "claveCarla123");
        MvcResult loginResult = mockMvc.perform(post("/api/v1/clientes/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new ClienteLoginRequest("carla@test.com", "claveCarla123"))))
                .andExpect(status().isOk())
                .andReturn();
        Cookie cookieOriginal = loginResult.getResponse().getCookie("clienteRefreshToken");

        MvcResult refreshResult = mockMvc.perform(post("/api/v1/clientes/refresh").cookie(cookieOriginal))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").isNotEmpty())
                .andReturn();
        Cookie cookieNueva = refreshResult.getResponse().getCookie("clienteRefreshToken");

        // El refresh token siempre difiere (lleva jti único); el access token puede
        // coincidir si se emite dentro del mismo segundo de reloj, ya que sus claims
        // (id/subject/rol/iat/exp) no incluyen ningún nonce - no es un bug, así que
        // no se compara aquí, solo se valida la rotación real: la cookie.
        assertNotEquals(cookieOriginal.getValue(), cookieNueva.getValue());

        mockMvc.perform(post("/api/v1/clientes/refresh").cookie(cookieOriginal))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.mensaje").value("Refresh token expirado o inválido"));
    }

    @Test
    @DisplayName("Logout revoca el refresh token, limpia la cookie, y deja el refresh posterior en 401")
    void logout_deberiaRevocarYLimpiarCookie() throws Exception {
        registrarCliente("Diego", "Molina", "555-C9", "diego@test.com", "claveDiego123");
        MvcResult loginResult = mockMvc.perform(post("/api/v1/clientes/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new ClienteLoginRequest("diego@test.com", "claveDiego123"))))
                .andExpect(status().isOk())
                .andReturn();
        Cookie cookie = loginResult.getResponse().getCookie("clienteRefreshToken");

        MvcResult logoutResult = mockMvc.perform(post("/api/v1/clientes/logout").cookie(cookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mensaje").value("Sesión cerrada correctamente"))
                .andReturn();
        Cookie cookieLimpia = logoutResult.getResponse().getCookie("clienteRefreshToken");
        assertNotNull(cookieLimpia);
        assertEquals(0, cookieLimpia.getMaxAge());

        mockMvc.perform(post("/api/v1/clientes/refresh").cookie(cookie))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("Un token de Cliente no puede listar todos los clientes (listado completo es solo staff)")
    void listarClientes_conTokenDeCliente_deberiaDevolver403() throws Exception {
        registrarCliente("Emilia", "Torres", "555-C10", "emilia@test.com", "claveEmilia123");
        MvcResult loginResult = mockMvc.perform(post("/api/v1/clientes/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new ClienteLoginRequest("emilia@test.com", "claveEmilia123"))))
                .andExpect(status().isOk())
                .andReturn();
        String token = extraerCampo(loginResult, "accessToken");

        mockMvc.perform(get("/api/v1/clientes").header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("Un token de Cliente puede ver su propio registro por id")
    void obtenerPorId_conTokenDeClientePropio_deberiaDevolver200() throws Exception {
        registrarCliente("Nico", "Vega", "555-C11", "nico@test.com", "claveNico123");
        MvcResult loginResult = mockMvc.perform(post("/api/v1/clientes/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new ClienteLoginRequest("nico@test.com", "claveNico123"))))
                .andExpect(status().isOk())
                .andReturn();
        String token = extraerCampo(loginResult, "accessToken");
        String propioId = objectMapper.readTree(loginResult.getResponse().getContentAsString())
                .get("cliente").get("id").asText();

        mockMvc.perform(get("/api/v1/clientes/" + propioId).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(Integer.parseInt(propioId)))
                .andExpect(jsonPath("$.contrasena").doesNotExist());
    }

    @Test
    @DisplayName("Un token de Cliente no puede ver el registro de otro cliente por id")
    void obtenerPorId_conTokenDeOtroCliente_deberiaDevolver403() throws Exception {
        Cliente otroCliente = clienteRepository.save(
                new Cliente(null, "Ajeno", "Perez", "555-C12", "555-C12", null, null, EstadoCliente.INACTIVO, null));
        registrarCliente("Nico", "Vega", "555-C13", "nico2@test.com", "claveNico123");
        MvcResult loginResult = mockMvc.perform(post("/api/v1/clientes/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new ClienteLoginRequest("nico2@test.com", "claveNico123"))))
                .andExpect(status().isOk())
                .andReturn();
        String token = extraerCampo(loginResult, "accessToken");

        mockMvc.perform(get("/api/v1/clientes/" + otroCliente.getId()).header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("GET /clientes/{id} de un socio con un pago vigente devuelve su fechaVencimiento, sin exponer montos ni contraseña")
    void obtenerPorId_conPagoVigente_deberiaDevolverFechaVencimientoSinDatosMonetarios() throws Exception {
        Cliente cliente = clienteRepository.save(
                new Cliente(null, "Rocio", "Alonso", "555-C14", "555-C14", null, null, EstadoCliente.ACTIVO, null));
        Plan plan = planRepository.findAll().stream().findFirst()
                .orElseThrow(() -> new IllegalStateException("No hay planes sembrados por DataInitializer"));
        LocalDate fechaVencimientoEsperada = LocalDate.now().plusDays(plan.getDuracion());

        Pago pago = new Pago();
        pago.setCliente(cliente);
        pago.setPlan(plan);
        pago.setMontoAbonado(plan.getPrecio());
        pago.setFechaPago(LocalDate.now());
        pago.setFechaVencimiento(fechaVencimientoEsperada);
        pagoRepository.save(pago);

        String tokenAdmin = loguearComoAdmin();

        mockMvc.perform(get("/api/v1/clientes/" + cliente.getId())
                        .header("Authorization", "Bearer " + tokenAdmin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fechaVencimiento").value(fechaVencimientoEsperada.toString()))
                .andExpect(jsonPath("$.montoAbonado").doesNotExist())
                .andExpect(jsonPath("$.contrasena").doesNotExist());
    }


    @Test
    @DisplayName("POST /clientes con id y estado en el body debe ignorarlos: el socio nuevo queda con id propio e INACTIVO")
    void crear_conIdYEstadoEnElBody_deberiaIgnorarlos() throws Exception {
        String tokenAdmin = loguearComoAdmin();

        // ClienteRequest no tiene campos "id" ni "estado", así que Jackson simplemente
        // ignora estas dos claves de más del JSON en vez de bindearlas (a diferencia de
        // la versión vieja, que recibía la entidad Cliente completa y sí las aceptaba).
        String cuerpoConCamposDeMas = """
                {
                  "nombre": "Intruso",
                  "apellido": "Test",
                  "telefono": "555-X1",
                  "documento": "30111222",
                  "id": 99,
                  "estado": "ACTIVO"
                }
                """;

        MvcResult resultado = mockMvc.perform(post("/api/v1/clientes")
                        .header("Authorization", "Bearer " + tokenAdmin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(cuerpoConCamposDeMas))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.estado").value("INACTIVO"))
                .andReturn();

        Integer idGenerado = objectMapper.readTree(resultado.getResponse().getContentAsString())
                .get("id").asInt();
        assertNotEquals(99, idGenerado);

        Cliente guardado = clienteRepository.findById(idGenerado).orElseThrow();
        assertEquals(EstadoCliente.INACTIVO, guardado.getEstado());
    }

    @Test
    @DisplayName("POST /clientes sin nombre debe devolver 400 por validación")
    void crear_sinNombre_deberiaDevolver400() throws Exception {
        String tokenAdmin = loguearComoAdmin();

        String cuerpoInvalido = """
                {
                  "apellido": "SinNombre"
                }
                """;

        mockMvc.perform(post("/api/v1/clientes")
                        .header("Authorization", "Bearer " + tokenAdmin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(cuerpoInvalido))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errores.nombre").isNotEmpty());
    }

    @Test
    @DisplayName("GET /clientes debe devolver la forma paginada")
    void listarClientes_deberiaDevolverFormaPaginada() throws Exception {
        clienteRepository.save(
                new Cliente(null, "Marisa", "Ortega", "555-P1", "555-P1", null, null, EstadoCliente.ACTIVO, null));
        String tokenAdmin = loguearComoAdmin();

        mockMvc.perform(get("/api/v1/clientes").header("Authorization", "Bearer " + tokenAdmin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.contenido").isArray())
                .andExpect(jsonPath("$.pagina").value(0))
                .andExpect(jsonPath("$.tamanio").value(20))
                .andExpect(jsonPath("$.totalElementos").isNumber());
    }

    @Test
    @DisplayName("PUT /clientes/{id} debe devolver un ClienteResponse sin contraseña ni código de activación")
    void actualizar_deberiaDevolverClienteResponseSinCamposSensibles() throws Exception {
        Cliente cliente = clienteRepository.save(
                new Cliente(null, "Hernan", "Diaz", "555-P2", "555-P2", null, null, EstadoCliente.INACTIVO, null));
        String tokenAdmin = loguearComoAdmin();

        String cuerpo = """
                {
                  "nombre": "Hernan Actualizado",
                  "apellido": "Diaz",
                  "telefono": "555-P2-NUEVO",
                  "documento": "30.111.333"
                }
                """;

        mockMvc.perform(put("/api/v1/clientes/" + cliente.getId())
                        .header("Authorization", "Bearer " + tokenAdmin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(cuerpo))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.nombre").value("Hernan Actualizado"))
                .andExpect(jsonPath("$.telefono").value("555-P2-NUEVO"))
                // Se guarda normalizado: entra con puntos, sale sin.
                .andExpect(jsonPath("$.documento").value("30111333"))
                .andExpect(jsonPath("$.contrasena").doesNotExist())
                .andExpect(jsonPath("$.codigoActivacion").doesNotExist());
    }

    @Test
    @DisplayName("PATCH /clientes/{id}/estado debe devolver un ClienteResponse sin contraseña ni código de activación")
    void cambiarEstado_deberiaDevolverClienteResponseSinCamposSensibles() throws Exception {
        Cliente cliente = clienteRepository.save(
                new Cliente(null, "Yamila", "Ruiz", "555-P3", "555-P3", null, null, EstadoCliente.INACTIVO, null));
        String tokenAdmin = loguearComoAdmin();

        mockMvc.perform(patch("/api/v1/clientes/" + cliente.getId() + "/estado")
                        .header("Authorization", "Bearer " + tokenAdmin)
                        .param("nuevoEstado", "INACTIVO"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.estado").value("INACTIVO"))
                .andExpect(jsonPath("$.contrasena").doesNotExist())
                .andExpect(jsonPath("$.codigoActivacion").doesNotExist());
    }

    @Test
    @DisplayName("PATCH /clientes/{id}/estado tampoco acepta MOROSO: lo calcula el vencimiento")
    void cambiarEstado_aMoroso_deberiaDevolver400() throws Exception {
        Cliente cliente = clienteRepository.save(
                new Cliente(null, "Nilda", "Paz", "555-P10", "555-P10", null, null, EstadoCliente.INACTIVO, null));
        String tokenAdmin = loguearComoAdmin();

        mockMvc.perform(patch("/api/v1/clientes/" + cliente.getId() + "/estado")
                        .header("Authorization", "Bearer " + tokenAdmin)
                        .param("nuevoEstado", "MOROSO"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("PATCH /clientes/{id}/estado no puede activar a un socio: eso lo hace un pago")
    void cambiarEstado_aActivo_deberiaDevolver400() throws Exception {
        Cliente cliente = clienteRepository.save(
                new Cliente(null, "Bruno", "Paz", "555-P9", "555-P9", null, null, EstadoCliente.INACTIVO, null));
        String tokenAdmin = loguearComoAdmin();

        mockMvc.perform(patch("/api/v1/clientes/" + cliente.getId() + "/estado")
                        .header("Authorization", "Bearer " + tokenAdmin)
                        .param("nuevoEstado", "ACTIVO"))
                .andExpect(status().isBadRequest());

        assertEquals(EstadoCliente.INACTIVO,
                clienteRepository.findById(cliente.getId()).orElseThrow().getEstado());
    }

    @Test
    @DisplayName("GET /clientes/buscar sin coincidencias debe devolver una lista vacía, no un error")
    void buscarPorNombre_sinCoincidencias_deberiaDevolverListaVacia() throws Exception {
        String tokenAdmin = loguearComoAdmin();

        mockMvc.perform(get("/api/v1/clientes/buscar")
                        .param("nombre", "NadieConEsteNombre")
                        .header("Authorization", "Bearer " + tokenAdmin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray())
                .andExpect(jsonPath("$").isEmpty());
    }

    @Test
    @DisplayName("GET /clientes/buscar con coincidencia debe devolver una lista con ese cliente")
    void buscarPorNombre_conCoincidencia_deberiaDevolverListaConElCliente() throws Exception {
        clienteRepository.save(
                new Cliente(null, "NombreUnicoBusqueda", "Apellido", "555-P4", "555-P4", null, null, EstadoCliente.INACTIVO, null));
        String tokenAdmin = loguearComoAdmin();

        mockMvc.perform(get("/api/v1/clientes/buscar")
                        .param("nombre", "NombreUnicoBusqueda")
                        .header("Authorization", "Bearer " + tokenAdmin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].nombre").value("NombreUnicoBusqueda"))
                .andExpect(jsonPath("$[0].contrasena").doesNotExist());
    }

    @Test
    @DisplayName("El documento se guarda normalizado: entra con puntos y sale sin")
    void crear_conDocumentoConPuntos_deberiaGuardarloNormalizado() throws Exception {
        String tokenAdmin = loguearComoAdmin();

        mockMvc.perform(post("/api/v1/clientes")
                        .header("Authorization", "Bearer " + tokenAdmin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(CUERPO_CON_PUNTOS))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.documento").value("28444555"));
    }

    @Test
    @DisplayName("El mismo documento escrito distinto es el mismo socio: la segunda alta da 409")
    void crear_conDocumentoYaUsadoEscritoDistinto_deberiaDevolver409() throws Exception {
        // Sin normalizar, 28.444.666 y 28444666 entrarian como dos socios distintos siendo
        // la misma persona, y el UNIQUE no serviria para nada: volveria el problema de los
        // homonimos con otra cara.
        String tokenAdmin = loguearComoAdmin();

        mockMvc.perform(post("/api/v1/clientes")
                        .header("Authorization", "Bearer " + tokenAdmin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(CUERPO_DUPLICADO_1))
                .andExpect(status().isCreated());

        mockMvc.perform(post("/api/v1/clientes")
                        .header("Authorization", "Bearer " + tokenAdmin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(CUERPO_DUPLICADO_2))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.mensaje").value(org.hamcrest.Matchers.containsString("28444666")));
    }

    @Test
    @DisplayName("Un alta sin documento devuelve 400 y no crea nada")
    void crear_sinDocumento_deberiaDevolver400() throws Exception {
        String tokenAdmin = loguearComoAdmin();

        mockMvc.perform(post("/api/v1/clientes")
                        .header("Authorization", "Bearer " + tokenAdmin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(CUERPO_SIN_DOCUMENTO))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errores.documento").isNotEmpty());
    }

    @Test
    @DisplayName("Editar un socio dejandole su propio documento no es un conflicto")
    void actualizar_conSuPropioDocumento_deberiaDevolver200() throws Exception {
        Cliente cliente = clienteRepository.save(
                new Cliente(null, "Ruben", "Sosa", "555-D1", "27333444", null, null,
                        EstadoCliente.INACTIVO, null));
        String tokenAdmin = loguearComoAdmin();

        mockMvc.perform(put("/api/v1/clientes/" + cliente.getId())
                        .header("Authorization", "Bearer " + tokenAdmin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(CUERPO_MISMO_DOCUMENTO))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.documento").value("27333444"));
    }

    @Test
    @DisplayName("Editar el documento de un socio al de otro devuelve 409")
    void actualizar_conDocumentoDeOtroSocio_deberiaDevolver409() throws Exception {
        clienteRepository.save(new Cliente(null, "Ana", "Gil", "555-D2", "26222333", null, null,
                EstadoCliente.INACTIVO, null));
        Cliente cliente = clienteRepository.save(
                new Cliente(null, "Elsa", "Gil", "555-D3", "26222444", null, null,
                        EstadoCliente.INACTIVO, null));
        String tokenAdmin = loguearComoAdmin();

        mockMvc.perform(put("/api/v1/clientes/" + cliente.getId())
                        .header("Authorization", "Bearer " + tokenAdmin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(CUERPO_DOCUMENTO_AJENO))
                .andExpect(status().isConflict());

        assertEquals("26222444", clienteRepository.findById(cliente.getId()).orElseThrow().getDocumento());
    }

    @Test
    @DisplayName("Dos socios homonimos se distinguen por el documento en el listado")
    void listar_conHomonimos_deberiaDistinguirlosPorDocumento() throws Exception {
        // El caso que motivo toda la fase: sin el documento, estas dos filas eran identicas
        // caracter por caracter y no habia forma de saber cual era cual.
        clienteRepository.save(new Cliente(null, "Juan", "Perez", "555-D4", "20111222", null, null,
                EstadoCliente.INACTIVO, null));
        clienteRepository.save(new Cliente(null, "Juan", "Perez", "555-D5", "45999888", null, null,
                EstadoCliente.INACTIVO, null));
        String tokenAdmin = loguearComoAdmin();

        mockMvc.perform(get("/api/v1/clientes")
                        .header("Authorization", "Bearer " + tokenAdmin)
                        .param("size", "200"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.contenido[?(@.documento == '20111222')].nombre").value("Juan"))
                .andExpect(jsonPath("$.contenido[?(@.documento == '45999888')].nombre").value("Juan"));
    }

    private static final String CUERPO_CON_PUNTOS = "{\"nombre\":\"Nadia\", \"apellido\":\"Luna\", \"telefono\":\"555-D9\", \"documento\":\"28.444.555\"}";
    private static final String CUERPO_DUPLICADO_1 = "{\"nombre\":\"Primer\", \"apellido\":\"Socio\", \"telefono\":\"555-D10\", \"documento\":\"28444666\"}";
    private static final String CUERPO_DUPLICADO_2 = "{\"nombre\":\"Segundo\", \"apellido\":\"Socio\", \"telefono\":\"555-D11\", \"documento\":\"28.444.666\"}";
    private static final String CUERPO_SIN_DOCUMENTO = "{\"nombre\":\"Sin\", \"apellido\":\"Documento\", \"telefono\":\"555-D12\"}";
    private static final String CUERPO_MISMO_DOCUMENTO = "{\"nombre\":\"Ruben\", \"apellido\":\"Sosa\", \"telefono\":\"555-D1\", \"documento\":\"27.333.444\"}";
    private static final String CUERPO_DOCUMENTO_AJENO = "{\"nombre\":\"Elsa\", \"apellido\":\"Gil\", \"telefono\":\"555-D3\", \"documento\":\"26222333\"}";

    private String loguearComoAdmin() throws Exception {
        MvcResult resultado = mockMvc.perform(post("/api/v1/usuarios/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new LoginRequest("admin", "admin123456789"))))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(resultado.getResponse().getContentAsString()).get("accessToken").asText();
    }

    private void registrarCliente(String nombre, String apellido, String telefono,
                                   String email, String contrasena) throws Exception {
        // El teléfono ya es único por test y cabe en el VARCHAR(10) de codigo_activacion,
        // así que sirve como código de activación de prueba sin riesgo de colisión.
        Cliente cliente = clienteRepository.save(
                new Cliente(null, nombre, apellido, telefono, telefono, null, null, EstadoCliente.INACTIVO, telefono));

        mockMvc.perform(post("/api/v1/clientes/registro")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new ClienteRegistroRequest(cliente.getCodigoActivacion(), email, contrasena))))
                .andExpect(status().isOk());
    }

    private String extraerCampo(MvcResult resultado, String campo) throws Exception {
        JsonNode json = objectMapper.readTree(resultado.getResponse().getContentAsString());
        return json.get(campo).asText();
    }

    @Test
    @DisplayName("Ordenar por un campo que no existe devuelve 400 nombrando el campo, no 500")
    void listarClientes_conSortInexistente_deberiaDevolver400() throws Exception {
        mockMvc.perform(get("/api/v1/clientes").param("sort", "noExiste,asc")
                        .header("Authorization", "Bearer " + loguearComoAdmin()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.mensaje").value("No se puede ordenar por 'noExiste'"));
    }

    @Test
    @DisplayName("Ordenar por un campo que existe sigue ordenando")
    void listarClientes_conSortValido_deberiaOrdenar() throws Exception {
        clienteRepository.save(new Cliente(null, "Orden", "Zzzzordenb", "555-S01", "555S01", null, null, EstadoCliente.INACTIVO, null));
        clienteRepository.save(new Cliente(null, "Orden", "Zzzzordena", "555-S02", "555S02", null, null, EstadoCliente.INACTIVO, null));

        mockMvc.perform(get("/api/v1/clientes").param("sort", "apellido,desc").param("size", "2")
                        .header("Authorization", "Bearer " + loguearComoAdmin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.contenido[0].apellido").value("Zzzzordenb"))
                .andExpect(jsonPath("$.contenido[1].apellido").value("Zzzzordena"));
    }

    @Test
    @DisplayName("GET /clientes?estado=MOROSO debe traer solo socios morosos")
    void listarClientes_filtradoPorEstado_deberiaTraerSoloEseEstado() throws Exception {
        Cliente moroso = clienteRepository.save(
                new Cliente(null, "Filtro", "Moroso", "555-F1", "555-F1", null, null, EstadoCliente.MOROSO, null));
        clienteRepository.save(
                new Cliente(null, "Filtro", "Activo", "555-F2", "555-F2", null, null, EstadoCliente.ACTIVO, null));
        String tokenAdmin = loguearComoAdmin();

        MvcResult resultado = mockMvc.perform(get("/api/v1/clientes")
                        .param("estado", "MOROSO").param("size", "1000")
                        .header("Authorization", "Bearer " + tokenAdmin))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode contenido = objectMapper.readTree(resultado.getResponse().getContentAsString()).get("contenido");
        boolean apareceElMoroso = false;
        for (JsonNode socio : contenido) {
            assertEquals("MOROSO", socio.get("estado").asText());
            apareceElMoroso |= socio.get("id").asInt() == moroso.getId();
        }
        assertTrue(apareceElMoroso);
    }

    @Test
    @DisplayName("GET /clientes?estado= con un estado que no existe debe devolver 400")
    void listarClientes_conEstadoInexistente_deberiaDevolver400() throws Exception {
        mockMvc.perform(get("/api/v1/clientes").param("estado", "VENCIDO")
                        .header("Authorization", "Bearer " + loguearComoAdmin()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.mensaje").value("El parámetro 'estado' tiene un valor inválido"));
    }

    @Test
    @DisplayName("GET /clientes con sort por campos ocultos o sensibles debe devolver 400")
    void listarClientes_conSortPorCampoOculto_deberiaDevolver400() throws Exception {
        mockMvc.perform(get("/api/v1/clientes").param("sort", "codigoActivacion,asc")
                        .header("Authorization", "Bearer " + loguearComoAdmin()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.mensaje").value("No se puede ordenar por 'codigoActivacion'"));

        mockMvc.perform(get("/api/v1/clientes").param("sort", "contrasena,asc")
                        .header("Authorization", "Bearer " + loguearComoAdmin()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.mensaje").value("No se puede ordenar por 'contrasena'"));
    }

    @Test
    @DisplayName("GET /clientes?sort=ordenEstado,asc debe ordenar ACTIVO, MOROSO, INACTIVO (no alfabético)")
    void listarClientes_ordenadoPorOrdenEstado_deberiaSeguirElOrdenDelMostrador() throws Exception {
        clienteRepository.save(
                new Cliente(null, "Orden", "Inactivo", "555-O1", "555-O1", null, null, EstadoCliente.INACTIVO, null));
        clienteRepository.save(
                new Cliente(null, "Orden", "Moroso", "555-O2", "555-O2", null, null, EstadoCliente.MOROSO, null));
        clienteRepository.save(
                new Cliente(null, "Orden", "Activo", "555-O3", "555-O3", null, null, EstadoCliente.ACTIVO, null));
        String tokenAdmin = loguearComoAdmin();

        MvcResult resultado = mockMvc.perform(get("/api/v1/clientes")
                        .param("sort", "ordenEstado,asc").param("size", "1000")
                        .header("Authorization", "Bearer " + tokenAdmin))
                .andExpect(status().isOk())
                .andReturn();

        // Alfabético quedaría INACTIVO antes que MOROSO: cada fila tiene que estar en un
        // estado igual o "más abajo" que la anterior en el orden ACTIVO, MOROSO, INACTIVO.
        JsonNode contenido = objectMapper.readTree(resultado.getResponse().getContentAsString()).get("contenido");
        int posicionAnterior = -1;
        for (JsonNode socio : contenido) {
            int posicion = List.of("ACTIVO", "MOROSO", "INACTIVO").indexOf(socio.get("estado").asText());
            assertTrue(posicion >= posicionAnterior, "Orden roto en el socio " + socio.get("id"));
            posicionAnterior = posicion;
        }
    }

    @Test
    @DisplayName("PUT /clientes/cambiar-contrasena permite al socio cambiar su clave y volver a iniciar sesión con la nueva")
    void cambiarContrasena_comoSocio_deberiaCambiarClaveYPermitirLoginConLaNueva() throws Exception {
        registrarCliente("Lucas", "Mendez", "555-CC1", "lucas.cambio@test.com", "claveVieja123");
        MvcResult loginInicial = mockMvc.perform(post("/api/v1/clientes/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new ClienteLoginRequest("lucas.cambio@test.com", "claveVieja123"))))
                .andExpect(status().isOk())
                .andReturn();
        String token = extraerCampo(loginInicial, "accessToken");

        mockMvc.perform(put("/api/v1/clientes/cambiar-contrasena")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new CambioContrasenaRequest("claveVieja123", "claveNueva123"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value("lucas.cambio@test.com"))
                .andExpect(jsonPath("$.contrasena").doesNotExist())
                .andExpect(jsonPath("$.codigoActivacion").doesNotExist());

        // `iat` tiene precisión de segundos y sesionesValidasDesde < emitidoEn descarta el mismo segundo.
        Thread.sleep(1100);

        mockMvc.perform(post("/api/v1/clientes/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new ClienteLoginRequest("lucas.cambio@test.com", "claveVieja123"))))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/api/v1/clientes/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new ClienteLoginRequest("lucas.cambio@test.com", "claveNueva123"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").isNotEmpty());
    }

    @Test
    @DisplayName("POST /clientes/{id}/resetear-acceso por ADMIN genera nuevo código sin exponer contraseña y permite re-registro y login")
    void resetearAcceso_comoAdmin_deberiaGenerarCodigoYPermitirReRegistroEInicioDeSesion() throws Exception {
        registrarCliente("Valeria", "Castro", "555-RA1", "valeria.reset@test.com", "claveVieja123");
        Cliente socio = clienteRepository.findByEmailIgnoreCase("valeria.reset@test.com").orElseThrow();
        String tokenAdmin = loguearComoAdmin();

        MvcResult resetResult = mockMvc.perform(post("/api/v1/clientes/" + socio.getId() + "/resetear-acceso")
                        .header("Authorization", "Bearer " + tokenAdmin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(socio.getId()))
                .andExpect(jsonPath("$.codigoActivacion").isNotEmpty())
                .andExpect(jsonPath("$.contrasena").doesNotExist())
                .andReturn();

        String nuevoCodigo = extraerCampo(resetResult, "codigoActivacion");
        Cliente despuesDeReset = clienteRepository.findById(socio.getId()).orElseThrow();
        assertNull(despuesDeReset.getContrasena());
        assertEquals("valeria.reset@test.com", despuesDeReset.getEmail());

        mockMvc.perform(post("/api/v1/clientes/registro")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new ClienteRegistroRequest(nuevoCodigo, "valeria.reset@test.com", "claveNueva123"))))
                .andExpect(status().isOk());

        Thread.sleep(1100);

        mockMvc.perform(post("/api/v1/clientes/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new ClienteLoginRequest("valeria.reset@test.com", "claveNueva123"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").isNotEmpty());
    }

    @Test
    @DisplayName("POST /clientes/{id}/resetear-acceso por GERENCIA permite corregir el email en /registro e iniciar sesión")
    void resetearAcceso_comoGerencia_deberiaPermitirCorregirEmailYLoguearse() throws Exception {
        registrarCliente("Mateo", "Ibarra", "555-RG1", "mateo.mal@test.com", "claveVieja123");
        Cliente socio = clienteRepository.findByEmailIgnoreCase("mateo.mal@test.com").orElseThrow();
        String tokenGerencia = loguearComoGerencia("gerencia.clientes1");

        MvcResult resetResult = mockMvc.perform(post("/api/v1/clientes/" + socio.getId() + "/resetear-acceso")
                        .header("Authorization", "Bearer " + tokenGerencia))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.codigoActivacion").isNotEmpty())
                .andExpect(jsonPath("$.contrasena").doesNotExist())
                .andReturn();

        String nuevoCodigo = extraerCampo(resetResult, "codigoActivacion");

        mockMvc.perform(post("/api/v1/clientes/registro")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new ClienteRegistroRequest(nuevoCodigo, "mateo.bien@test.com", "claveCorregida123"))))
                .andExpect(status().isOk());

        Thread.sleep(1100);

        mockMvc.perform(post("/api/v1/clientes/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new ClienteLoginRequest("mateo.bien@test.com", "claveCorregida123"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cliente.email").value("mateo.bien@test.com"))
                .andExpect(jsonPath("$.accessToken").isNotEmpty());
    }

    private String loguearComoGerencia(String nombre) throws Exception {
        mockMvc.perform(post("/api/v1/usuarios")
                        .header("Authorization", "Bearer " + loguearComoAdmin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nombre\":\"" + nombre + "\",\"contrasena\":\"claveGerencia123\",\"rol\":\"GERENCIA\"}"))
                .andExpect(status().isCreated());
        MvcResult resultado = mockMvc.perform(post("/api/v1/usuarios/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new LoginRequest(nombre, "claveGerencia123"))))
                .andExpect(status().isOk())
                .andReturn();
        return extraerCampo(resultado, "accessToken");
    }
}
