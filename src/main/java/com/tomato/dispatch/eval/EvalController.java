package com.tomato.dispatch.eval;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.tomato.dispatch.eval.dto.EvalActorsRequest;
import com.tomato.dispatch.eval.dto.EvalActorsResponse;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;

@RestController
@RequestMapping("/api/eval")
@Tag(name = "Eval Hooks", description = "Flag-gated test harness endpoints (enabled via EVAL_ENABLED=true)")
public class EvalController {

    private final EvalService evalService;

    public EvalController(EvalService evalService) {
        this.evalService = evalService;
    }

    @PostMapping("/actors")
    @Operation(summary = "Create riders, restaurants, and customers for automated evaluation", description = """
            Enabled only when `EVAL_ENABLED=true` (returns `404 EVAL_DISABLED` otherwise).

            Returns:
            `{"riders": [{"id", "token", "capacity"}], "restaurants": [{"id", "token"}], "customers": [{"id", "token"}]}`
            """)
    public EvalActorsResponse createActors(@Valid @RequestBody EvalActorsRequest request) {
        return evalService.createActors(request);
    }
}
