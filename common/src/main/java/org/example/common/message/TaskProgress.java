package org.example.common.message;

import java.util.List;

public record TaskProgress(int percent, List<String> logLines) {}
