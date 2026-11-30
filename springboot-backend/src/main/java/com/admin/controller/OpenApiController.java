package com.admin.controller;


import com.admin.common.aop.LogAnnotation;
import com.admin.common.lang.R;
import javax.servlet.http.HttpServletResponse;

import com.admin.common.utils.Md5Util;
import com.admin.entity.User;
import com.admin.entity.UserTunnel;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import org.springframework.web.bind.annotation.*;

import java.util.Objects;
import java.util.LinkedHashMap;
import javax.servlet.http.HttpServletRequest;

@RestController
@CrossOrigin
@RequestMapping("/api/v1/open_api")
public class OpenApiController extends BaseController {

    @org.springframework.beans.factory.annotation.Value("${SUBSCRIPTION_PROXY_HOST:}")
    private String proxyHost;
    private final AttemptWindow sources = new AttemptWindow(120);
    private final AttemptWindow accounts = new AttemptWindow(10);

    // A fixed overflow bank keeps memory bounded without evicting active accounts.
    static final class AttemptWindow {
        private final int limit;
        private final LinkedHashMap<String,Integer> counts = new LinkedHashMap<>();
        private final int[] overflow = new int[512];
        private int salt = new java.security.SecureRandom().nextInt();
        private final java.util.function.LongSupplier clock;
        private long start;
        private long generation;
        AttemptWindow(int limit) {this(limit,System::nanoTime);}
        AttemptWindow(int limit,java.util.function.LongSupplier clock){this.limit=limit;this.clock=clock;this.start=clock.getAsLong();}
        synchronized long reserve(String key) {
            long now=clock.getAsLong();
            if(now-start>=60_000_000_000L){counts.clear();java.util.Arrays.fill(overflow,0);start=now;generation=(generation+1) & Long.MAX_VALUE;}
            if(counts.containsKey(key)||counts.size()<8192){
                int n=counts.getOrDefault(key,0); if(n>=limit)return -1;
                counts.put(key,n+1);
            } else {
                int i=Math.floorMod(key.hashCode() ^ salt,overflow.length);
                if(overflow[i]>=limit)return -1;overflow[i]++;
            }
            return generation;
        }
        synchronized void refund(String key,long window){
            if(generation!=window)return;
            Integer n=counts.get(key);
            if(n!=null){counts.put(key,Math.max(0,n-1));}
            else {int i=Math.floorMod(key.hashCode() ^ salt,overflow.length);if(overflow[i]>0)overflow[i]--;}
        }
    }

    private String source(HttpServletRequest request) {
        String peer=request.getRemoteAddr(), client=request.getHeader("X-Real-IP");
        if(proxyHost==null || proxyHost.isBlank() || client==null || !client.matches("[0-9a-fA-F:.]{2,45}"))return peer;
        try {
            for(java.net.InetAddress proxy:java.net.InetAddress.getAllByName(proxyHost))
                if(proxy.getHostAddress().equals(peer)||proxy.equals(java.net.InetAddress.getByName(peer)))
                    {
                        if(client.indexOf(':')>=0){
                            com.admin.common.utils.ForwardDestination.normalize("["+client+"]:1");
                            return java.net.InetAddress.getByName(client).getHostAddress();
                        }
                        if(!client.matches("[0-9.]+"))return peer;
                        com.admin.common.utils.ForwardDestination.normalize(client+":1");
                        String[] parts=client.split("\\.");
                        byte[] bytes=new byte[4];
                        for(int i=0;i<4;i++)bytes[i]=(byte)Integer.parseInt(parts[i]);
                        return java.net.InetAddress.getByAddress(bytes).getHostAddress();
                    }
        } catch(java.net.UnknownHostException | IllegalArgumentException ignored) {}
        return peer;
    }
    @LogAnnotation
    @GetMapping("/sub_store")
    public Object subscription(
            @RequestParam("user") String user,
            @RequestParam(value="pwd", required=false) String pwd,
            @RequestParam(value = "tunnel", required = false, defaultValue = "-1") String tunnel,
            HttpServletRequest request, HttpServletResponse response) {
        if (!request.getRequestURI().equals(request.getContextPath()+"/api/v1/open_api/sub_store")) {
            response.setStatus(404);return R.err("订阅地址无效");
        }
        String account=java.util.Objects.toString(user, "").trim().toLowerCase(java.util.Locale.ROOT);
        long slot=sources.reserve(source(request))<0 ? -1 : accounts.reserve(account);
        if(slot<0){response.setStatus(429);return R.err("订阅请求过于频繁");}
        // 校验 user 是否为空
        if (user == null || user.isEmpty()) {
            return R.err("用户不能为空");
        }
        String key = request.getParameter("key");
        if ((key == null || key.isEmpty()) && (pwd == null || pwd.isEmpty())) {
            return R.err("密码不能为空");
        }

        User userInfo = userService.getOne(new QueryWrapper<User>().eq("user", user));
        if (userInfo == null || !Objects.equals(userInfo.getStatus(), 1)) {
            return R.err("鉴权失败");
        }

        boolean authorized = key != null
                ? com.admin.common.utils.Credentials.digest(key).equals(userInfo.getSubscriptionHash())
                : userInfo.getSubscriptionHash() == null && com.admin.common.utils.Credentials.matches(pwd, userInfo.getPwd());
        if (!authorized || com.admin.common.utils.Credentials.initializing(userInfo)) {
            return R.err("鉴权失败");
        }

        if (key == null && !com.admin.common.utils.Credentials.upgradeVerified(userInfo,pwd,userService)) return R.err("凭据已变更，请重试");
        accounts.refund(account,slot);
        final long GIGA = 1024L * 1024L * 1024L;
        String headerValue;

        if ("-1".equals(tunnel)) {
            headerValue = buildSubscriptionHeader(
                    userInfo.getInFlow(),
                    userInfo.getOutFlow(),
                    userInfo.getFlow() * GIGA,
                    userInfo.getExpTime() == null ? 0 : userInfo.getExpTime() / 1000
            );
        } else {
            UserTunnel tunnelInfo = userTunnelService.getById(tunnel);
            if (tunnelInfo == null || !Objects.equals(tunnelInfo.getStatus(), 1)) return R.err("隧道不存在");
            if (!tunnelInfo.getUserId().toString().equals(userInfo.getId().toString())) return R.err("隧道不存在");
            headerValue = buildSubscriptionHeader(
                    tunnelInfo.getInFlow(),
                    tunnelInfo.getOutFlow(),
                    tunnelInfo.getFlow() * GIGA,
                    tunnelInfo.getExpTime() == null ? 0 : tunnelInfo.getExpTime() / 1000
            );
        }

        response.setHeader("subscription-userinfo", headerValue);
        return headerValue;
    }



    private String buildSubscriptionHeader(long upload, long download, long total, long expire) {
        return String.format("upload=%d; download=%d; total=%d; expire=%d", upload, download, total, expire);
    }


}
