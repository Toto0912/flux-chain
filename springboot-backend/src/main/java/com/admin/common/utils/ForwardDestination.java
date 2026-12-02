package com.admin.common.utils;

import java.net.URI;
import java.util.Arrays;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import com.admin.common.exception.ForwardValidationException;

public final class ForwardDestination {
    private static final Pattern LABEL = Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?");
    private ForwardDestination() {}

    public static String normalizeList(String value) {
        if (value == null) throw invalid();
        return Arrays.stream(value.split(",", -1)).map(String::trim)
                .map(ForwardDestination::normalize).collect(Collectors.joining(","));
    }

    public static String normalize(String address) {
        int colon = address.lastIndexOf(':');
        if (colon < 1) throw invalid();
        String host = address.substring(0, colon);
        String portText = address.substring(colon + 1);
        if (!portText.matches("[0-9]{1,5}")) throw invalid();
        int port = Integer.parseInt(portText);
        if (port < 1 || port > 65535) throw invalid();
        if (host.startsWith("[")) {
            if (!host.matches("\\[[0-9a-fA-F:.]+\\]")) throw invalid();
            if (host.contains(".")) validateIPv4(host.substring(host.lastIndexOf(':')+1,host.length()-1));
            try { if (URI.create("http://" + host).getHost() == null) throw invalid(); }
            catch (IllegalArgumentException ex) { throw invalid(); }
        } else {
            String labels = host.endsWith(".") ? host.substring(0, host.length() - 1) : host;
            String[] parts = labels.split("\\.", -1);
            if (host.matches("[0-9.]+")) {
                validateIPv4(host);
            } else if (labels.length() > 253 || !Arrays.stream(parts).allMatch(part -> LABEL.matcher(part).matches())) throw invalid();
        }
        return host + ":" + port;
    }

    private static void validateIPv4(String host){
        String[] parts=host.split("\\.",-1);
        if(parts.length!=4)throw invalid();
        for(String part:parts)if(!part.matches("0|[1-9][0-9]{0,2}") || Integer.parseInt(part)>255)throw invalid();
    }

    private static ForwardValidationException invalid() {
        return new ForwardValidationException("目标地址格式无效，请使用域名、IPv4 或带方括号的 IPv6 和十进制端口");
    }
}
