package com.rtm516.mcxboxbroadcast.core;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.Strictness;

final class XboxResponse {
    static final Gson JSON = new GsonBuilder().setStrictness(Strictness.STRICT).create();

    private XboxResponse() {
    }

    static final class StatusException extends Exception {
        private final int status;

        StatusException(int status) {
            super("HTTP " + status);
            this.status = status;
        }

        int status() {
            return status;
        }
    }

    static String string(JsonElement value) {
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
            ? value.getAsString() : null;
    }

    static JsonObject object(JsonElement value) {
        return value != null && value.isJsonObject() ? value.getAsJsonObject() : null;
    }

    static boolean isXuid(String xuid) {
        if (xuid == null || !xuid.matches("[1-9][0-9]{0,19}")) {
            return false;
        }
        try {
            Long.parseUnsignedLong(xuid);
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    static long unsignedInt(JsonElement value) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            return -1;
        }
        String number = value.getAsString();
        if (!number.matches("[0-9]{1,10}")) {
            return -1;
        }
        long parsed = Long.parseLong(number);
        return parsed <= 0xffff_ffffL ? parsed : -1;
    }
}
