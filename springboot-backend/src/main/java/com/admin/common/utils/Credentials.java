package com.admin.common.utils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

public final class Credentials {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private Credentials() {}

    public static String randomToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return ENCODER.encodeToString(bytes);
    }

    public static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    private static String derive(String password, byte[] salt) {
        PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, 210000, 256);
        try {
            return ENCODER.encodeToString(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded());
        } catch (java.security.GeneralSecurityException e) { throw new IllegalStateException(e); }
        finally { spec.clearPassword(); }
    }

    public static String hash(String password) {
        byte[] salt = new byte[16];
        RANDOM.nextBytes(salt);
        return "p2$" + ENCODER.encodeToString(salt) + "$" + derive(password, salt);
    }

    public static boolean matches(String password, String stored) {
        if (password == null || stored == null) return false;
        if (stored.startsWith("init:")) return stored.equals("init:" + digest(password));
        if (stored.matches("[a-fA-F0-9]{32}")) return stored.equalsIgnoreCase(Md5Util.md5(password));
        String[] parts = stored.split("\\$", -1);
        if (parts.length != 3 || !"p2".equals(parts[0])) return false;
        try {
            String hash = derive(password, Base64.getUrlDecoder().decode(parts[1]));
            return MessageDigest.isEqual(hash.getBytes(StandardCharsets.US_ASCII), parts[2].getBytes(StandardCharsets.US_ASCII));
        } catch (IllegalArgumentException invalid) { return false; }
    }

    public static boolean upgradeVerified(com.admin.entity.User user, String password, com.admin.service.UserService users) {
        if (!user.getPwd().matches("[a-fA-F0-9]{32}") || initializing(user)) return true;
        String upgraded = hash(password);
        if (users.update(new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<com.admin.entity.User>()
                .eq("id",user.getId()).eq("pwd",user.getPwd()).set("pwd",upgraded))) {
            user.setPwd(upgraded);
            return true;
        }
        return false;
    }

    public static boolean initializing(com.admin.entity.User user) {
        return Integer.valueOf(0).equals(user.getRoleId()) && user.getPwd() != null &&
                (user.getPwd().startsWith("init:") || user.getPwd().equals(Md5Util.md5("admin_user")) || user.getPwd().equals("!bootstrap"));
    }
}
