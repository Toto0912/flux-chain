package com.admin.common.exception;

import com.admin.common.lang.R;
import lombok.extern.slf4j.Slf4j;
import org.apache.catalina.connector.ClientAbortException;
import org.springframework.validation.BindingResult;
import org.springframework.validation.ObjectError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    //

    // 实体校验异常捕获
    //@ResponseStatus(HttpStatus.BAD_REQUEST)
    @ExceptionHandler(value = MethodArgumentNotValidException.class)
    public R MethodArgumentNotValidException(MethodArgumentNotValidException e) {
        BindingResult result = e.getBindingResult();
        ObjectError objectError = result.getAllErrors().stream().findFirst().get();
        log.info("实体校验异常：----------------{}", objectError.getDefaultMessage());
        return R.err(500, objectError.getDefaultMessage());
    }

    // 未授权异常捕获
    @ExceptionHandler(value = UnauthorizedException.class)
    public R handleUnauthorizedException(UnauthorizedException e) {
        log.info("未授权异常：----------------{}", e.getMessage());
        return R.err(401, e.getMessage());
    }

    @ExceptionHandler(ForwardValidationException.class)
    public R forwardValidation(ForwardValidationException error) {return R.err(400,error.getMessage());}

    @ExceptionHandler(org.springframework.dao.DuplicateKeyException.class)
    public R duplicate(org.springframework.dao.DuplicateKeyException failure) {
        String message = java.util.Objects.toString(failure.getMostSpecificCause().getMessage(), "");
        return R.err(409, message.contains("ux_user_login") ? "用户名已存在" : "记录已存在");
    }

    @ExceptionHandler(value = Exception.class)
    public R Exception(Exception e){
        String ref=java.util.UUID.randomUUID().toString();
        StackTraceElement site=java.util.Arrays.stream(e.getStackTrace()).filter(frame->frame.getClassName().startsWith("com.admin.")).findFirst().orElse(null);
        log.warn("请求异常 {} {} {}", ref,e.getClass().getSimpleName(),site);
        return R.err(-2,"请求处理失败 ("+ref+")");
    }

}