package com.duoc.gestor_biblioteca.exception;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.mock.http.MockHttpInputMessage;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import com.duoc.gestor_biblioteca.dto.ErrorResponse;

// Prueba unitaria: cada excepcion se traduce al codigo HTTP y mensaje que recibe el front.
class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    private static void verificar(ResponseEntity<ErrorResponse> respuesta, HttpStatus esperado, String mensaje) {
        assertThat(respuesta.getStatusCode()).isEqualTo(esperado);
        assertThat(respuesta.getBody()).isNotNull();
        assertThat(respuesta.getBody().status()).isEqualTo(esperado.value());
        assertThat(respuesta.getBody().mensaje()).isEqualTo(mensaje);
        assertThat(respuesta.getBody().timestamp()).isNotNull();
    }

    @Test
    void recursoNoEncontradoDevuelve404ConElMensaje() {
        verificar(handler.handleNoEncontrado(new RecursoNoEncontradoException("No existe la publicacion con id 99")),
                HttpStatus.NOT_FOUND, "No existe la publicacion con id 99");
    }

    @Test
    void conflictoDevuelve409ConElMensaje() {
        verificar(handler.handleConflicto(new ConflictoException("La publicacion ya existe")),
                HttpStatus.CONFLICT, "La publicacion ya existe");
    }

    @Test
    void argumentoInvalidoDevuelve400ConElMensaje() {
        verificar(handler.handleArgumentoInvalido(new IllegalArgumentException("Genero invalido")),
                HttpStatus.BAD_REQUEST, "Genero invalido");
    }

    @Test
    void accesoDenegadoDevuelve403SinRevelarElMotivoInterno() {
        verificar(handler.handleAccesoDenegado(new AccessDeniedException("detalle interno")),
                HttpStatus.FORBIDDEN, "No tienes permisos para realizar esta accion");
    }

    @Test
    void validacionDevuelve400ConUnDetallePorCampo() {
        BeanPropertyBindingResult errores = new BeanPropertyBindingResult(new Object(), "request");
        errores.addError(new FieldError("request", "titulo", "El titulo no puede estar vacio"));
        errores.addError(new FieldError("request", "resena", "La resena debe tener al menos 50 caracteres"));
        MethodArgumentNotValidException ex = mock(MethodArgumentNotValidException.class);
        when(ex.getBindingResult()).thenReturn(errores);

        ResponseEntity<ErrorResponse> respuesta = handler.handleValidacion(ex);

        verificar(respuesta, HttpStatus.BAD_REQUEST, "Error de validacion");
        assertThat(respuesta.getBody().detalles()).containsExactly(
                "titulo: El titulo no puede estar vacio",
                "resena: La resena debe tener al menos 50 caracteres");
    }

    @Test
    void jsonMalFormadoDevuelve400() {
        HttpMessageNotReadableException ex = new HttpMessageNotReadableException("JSON invalido",
                new MockHttpInputMessage(new byte[0]));
        verificar(handler.handleCuerpoInvalido(ex), HttpStatus.BAD_REQUEST,
                "El cuerpo de la peticion no es valido (JSON mal formado o valor no permitido)");
    }

    @Test
    void parametroConFormatoInvalidoDevuelve400IndicandoElParametro() {
        MethodArgumentTypeMismatchException ex = mock(MethodArgumentTypeMismatchException.class);
        when(ex.getName()).thenReturn("id");
        verificar(handler.handleTipoInvalido(ex), HttpStatus.BAD_REQUEST,
                "El parametro 'id' tiene un formato invalido");
    }

    @Test
    void rutaInexistenteDevuelve404() {
        verificar(handler.handleRutaNoEncontrada(mock(NoResourceFoundException.class)),
                HttpStatus.NOT_FOUND, "La ruta solicitada no existe");
    }

    @Test
    void metodoNoPermitidoDevuelve405IndicandoElMetodo() {
        verificar(handler.handleMetodoNoPermitido(new HttpRequestMethodNotSupportedException("DELETE")),
                HttpStatus.METHOD_NOT_ALLOWED, "El metodo DELETE no esta permitido para esta ruta");
    }

    @Test
    void errorInesperadoDevuelve500SinExponerElDetalle() {
        verificar(handler.handleErrorInesperado(new IllegalStateException("NullPointer en la capa X")),
                HttpStatus.INTERNAL_SERVER_ERROR, "Ocurrio un error inesperado, intente mas tarde");
    }
}
