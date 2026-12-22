package com.tomato.dispatch.support.dto;

import java.util.Map;

public record ToolCallRecord(String tool, Map<String, Object> arguments, String summary) {
}
