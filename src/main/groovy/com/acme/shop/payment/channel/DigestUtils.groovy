package com.acme.shop.payment.channel

import groovy.transform.CompileStatic

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/** 极简 SHA-256 工具，避免为了一个摘要方法引入 commons-codec。 */
@CompileStatic
final class DigestUtils {

    static String sha256Hex(String s) {
        def bytes = MessageDigest.getInstance('SHA-256').digest(s.getBytes(StandardCharsets.UTF_8))
        StringBuilder sb = new StringBuilder(bytes.length * 2)
        bytes.each { b -> sb.append(String.format('%02x', b & 0xFF)) }
        sb.toString()
    }

    private DigestUtils() {}
}
