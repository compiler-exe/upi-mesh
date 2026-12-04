package com.upimesh.server.web

import com.upimesh.server.core.ApiError
import com.upimesh.server.core.ApiException
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.web.HttpRequestMethodNotSupportedException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException
import org.springframework.web.servlet.resource.NoResourceFoundException

/** Every error leaves the API as {"error": "<code>", "message": "<human text>"} with a matching HTTP status. */
@RestControllerAdvice
class ErrorHandling {
    private val log = LoggerFactory.getLogger(ErrorHandling::class.java)

    @ExceptionHandler(ApiException::class)
    fun api(e: ApiException): ResponseEntity<ApiError> = ResponseEntity.status(e.status).body(ApiError(e.code, e.message ?: e.code))

    @ExceptionHandler(HttpMessageNotReadableException::class, MethodArgumentTypeMismatchException::class)
    fun badRequest(e: Exception): ResponseEntity<ApiError> =
        ResponseEntity.badRequest().body(ApiError("bad_request", "Request body or parameters are missing or malformed"))

    @ExceptionHandler(NoResourceFoundException::class)
    fun notFound(e: NoResourceFoundException): ResponseEntity<ApiError> =
        ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiError("not_found", "No such endpoint: /${e.resourcePath}"))

    @ExceptionHandler(HttpRequestMethodNotSupportedException::class)
    fun method(e: HttpRequestMethodNotSupportedException): ResponseEntity<ApiError> =
        ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).body(ApiError("method_not_allowed", e.message ?: "Method not allowed"))

    @ExceptionHandler(Exception::class)
    fun other(e: Exception): ResponseEntity<ApiError> {
        log.error("Unhandled error", e)
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(ApiError("internal_error", "Something went wrong on the server; try again"))
    }
}
