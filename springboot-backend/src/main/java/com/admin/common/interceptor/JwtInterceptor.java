package com.admin.common.interceptor;


import com.admin.common.exception.UnauthorizedException;
import com.admin.common.utils.AccountAccess;
import com.admin.entity.User;
import javax.annotation.Resource;
import org.springframework.util.StringUtils;
import org.springframework.web.servlet.HandlerInterceptor;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;


/**
 * JWT拦截器，验证用户是否登录
 */
public class JwtInterceptor implements HandlerInterceptor {

    @Resource
    private AccountAccess accounts;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String token = request.getHeader("Authorization");

        if (!StringUtils.hasText(token)) {
            throw new UnauthorizedException("未登录或token已过期");
        }


        User user = accounts.authenticate(token, request.getRequestURI().equals(request.getContextPath() + "/api/v1/user/updatePassword"));
        if (user == null) {
            throw new UnauthorizedException("无效的token或token已过期");
        }

        
        request.setAttribute("authenticatedUserId", user.getId());
        request.setAttribute("authenticatedRole", user.getRoleId());
        return true;
    }
} 