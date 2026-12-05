package org.example.common.dto;

import java.util.List;
import org.example.common.model.SchedulerPolicy;

/** GET /api/policy */
public record PolicyView(SchedulerPolicy active, List<SchedulerPolicy> available) {}
