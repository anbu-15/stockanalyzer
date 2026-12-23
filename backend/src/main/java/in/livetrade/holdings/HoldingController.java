package in.livetrade.holdings;

import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@RestController
@RequestMapping("/api/holdings")
public class HoldingController {
    private final HoldingRepository repository;

    public HoldingController(HoldingRepository repository) {
        this.repository = repository;
    }

    @GetMapping
    public List<HoldingEntity> list() {
        return repository.findAllByOrderBySymbolAsc();
    }

    @PostMapping
    @Transactional
    public ResponseEntity<HoldingEntity> upsert(@Valid @RequestBody HoldingRequest req) {
        String sym = req.symbol().trim().toUpperCase(Locale.ROOT);
        HoldingEntity entity = repository.findBySymbolIgnoreCase(sym).orElseGet(HoldingEntity::new);
        applyRequest(entity, sym, req);
        return ResponseEntity.ok(repository.save(entity));
    }

    @PutMapping("/{symbol}")
    @Transactional
    public ResponseEntity<?> update(@PathVariable String symbol, @Valid @RequestBody HoldingRequest req) {
        String sym = symbol.trim().toUpperCase(Locale.ROOT);
        return repository.findBySymbolIgnoreCase(sym)
            .<ResponseEntity<?>>map(entity -> {
                applyRequest(entity, sym, req);
                return ResponseEntity.ok(repository.save(entity));
            })
            .orElseGet(() -> ResponseEntity.status(404).body(Map.of("error", "Holding not found: " + sym)));
    }

    @DeleteMapping("/{symbol}")
    @Transactional
    public ResponseEntity<?> delete(@PathVariable String symbol) {
        String sym = symbol.trim().toUpperCase(Locale.ROOT);
        if (repository.findBySymbolIgnoreCase(sym).isEmpty()) {
            return ResponseEntity.status(404).body(Map.of("error", "Holding not found: " + sym));
        }
        repository.deleteBySymbolIgnoreCase(sym);
        return ResponseEntity.noContent().build();
    }

    private static void applyRequest(HoldingEntity entity, String sym, HoldingRequest req) {
        entity.setSymbol(sym);
        entity.setDisplayName(req.displayName().trim());
        entity.setSector(req.sector() != null && !req.sector().isBlank() ? req.sector().trim() : null);
        entity.setQty(req.qty());
        entity.setAvgBuyPrice(req.avgBuyPrice());
        entity.setRecordedPrice(req.recordedPrice());
        entity.setRecordedDate(req.recordedDate() != null ? req.recordedDate() : LocalDate.now());
        boolean isConfirmed = req.confirmed() != null ? req.confirmed() : (req.qty() != null && req.avgBuyPrice() != null);
        entity.setConfirmed(isConfirmed);
    }
}
