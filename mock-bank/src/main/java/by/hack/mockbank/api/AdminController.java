package by.hack.mockbank.api;

import by.hack.mockbank.fault.FaultRegistry;
import by.hack.mockbank.store.BankStore;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** Управление демо (CLAUDE.md 6.6): сбои и перезагрузка данных. Без X-Request-ID. */
@RestController
@RequestMapping("/admin")
public class AdminController {

    public record FaultRequest(String endpoint, String mode) {}

    private final FaultRegistry faults;
    private final BankStore store;

    public AdminController(FaultRegistry faults, BankStore store) {
        this.faults = faults;
        this.store = store;
    }

    @GetMapping("/faults")
    public Map<String, String> faults() {
        return faults.active();
    }

    @PostMapping("/faults")
    public Map<String, String> setFault(@RequestBody FaultRequest req) {
        faults.set(req.endpoint(), req.mode());
        return faults.active();
    }

    /** Перечитать data/ и выключить все сбои. */
    @PostMapping("/reset")
    public Map<String, Object> reset() {
        store.reload();
        faults.clear();
        return Map.of("status", "ok", "faults", faults.active());
    }
}
