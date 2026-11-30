package com.admin.common.aop;

import com.admin.common.lang.R;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.JoinPoint;
import org.aspectj.lang.annotation.*;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@Component
@Aspect
@Slf4j
public class LogAspect {
    @Pointcut("@annotation(com.admin.common.aop.LogAnnotation)")
    public void pt() {}

    @AfterReturning(value = "pt()", returning = "returnValue")
    public void log(JoinPoint point, Object returnValue) {
        String method = point.getSignature().getName();
        if (method.equals("confirmRetired") && point.getArgs().length==1 && point.getArgs()[0] instanceof java.util.Map<?,?> params) {
            log.info("退役确认 用户 {} 规则 {} 节点 {} 结果 {}",actor(),positive(params.get("id")),positive(params.get("nodeId")),
                returnValue instanceof R result ? result.getCode() : null);
            return;
        }
        boolean mutation = method.matches("^(create|update|delete|forceDelete|assign|remove|pause|resume|setStatus).*");
        if (!mutation && !log.isDebugEnabled()) return;
        String operation = point.getTarget().getClass().getSimpleName() + "." + method;
        Object code = returnValue instanceof R ? ((R) returnValue).getCode() : "OK";
        if (mutation) log.info("操作 {} 用户 {} 结果 {}", operation, actor(), code);
        else log.debug("操作 {} 用户 {} 结果 {}", operation, actor(), code);
    }

    @AfterThrowing(value = "pt()", throwing = "ex")
    public void recordLog(JoinPoint point, Exception ex) {
        log.error("操作 {} 用户 {} 异常类型 {}", point.getSignature().getName(), actor(), ex.getClass().getSimpleName());
    }

    private Long positive(Object value){
        if (!(value instanceof Number || value instanceof String)) return null;
        try {long id=Long.parseLong(value.toString());return id>0?id:null;}
        catch(NumberFormatException ignored){return null;}
    }

    private Object actor() {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes)) return "anonymous";
        ServletRequestAttributes context = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        Object id = context.getRequest().getAttribute("authenticatedUserId");
        return id == null ? "anonymous" : id;
    }
}
