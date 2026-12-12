package dev.agentic.shortener.web;

import dev.agentic.shortener.domain.*;
import jakarta.validation.ConstraintViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;

/** RFC 9457 problem+json for every client-visible error; no stack traces or internals leak. */
@RestControllerAdvice
public class ApiExceptionHandler {

    @ExceptionHandler(LinkNotFoundException.class)
    public ProblemDetail notFound(LinkNotFoundException e) {
        return problem(HttpStatus.NOT_FOUND, "Link not found", e.getMessage());
    }

    @ExceptionHandler(LinkExpiredException.class)
    public ProblemDetail expired(LinkExpiredException e) {
        return problem(HttpStatus.GONE, "Link expired", e.getMessage());
    }

    @ExceptionHandler(AliasConflictException.class)
    public ProblemDetail conflict(AliasConflictException e) {
        return problem(HttpStatus.CONFLICT, "Alias unavailable", e.getMessage());
    }

    @ExceptionHandler(InvalidRequestException.class)
    public ProblemDetail invalid(InvalidRequestException e) {
        return problem(HttpStatus.BAD_REQUEST, "Invalid request", e.getMessage());
    }

    @ExceptionHandler(InvalidUrlException.class)
    public ProblemDetail invalidUrl(InvalidUrlException e) {
        return problem(HttpStatus.BAD_REQUEST, "Invalid URL", e.getMessage());
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, ConstraintViolationException.class,
            HandlerMethodValidationException.class, HttpMessageNotReadableException.class})
    public ProblemDetail badRequest(Exception e) {
        return problem(HttpStatus.BAD_REQUEST, "Invalid request", "The request body or path is invalid");
    }

    @ExceptionHandler(CodeSpaceExhaustedException.class)
    public ProblemDetail exhausted(CodeSpaceExhaustedException e) {
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "Temporarily unable to allocate a code", "Please retry");
    }

    static ProblemDetail problem(HttpStatus status, String title, String detail) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(status, detail);
        pd.setTitle(title);
        return pd;
    }
}
