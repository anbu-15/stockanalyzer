package in.livetrade.holdings;

import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
import java.util.Optional;

public interface HoldingRepository extends JpaRepository<HoldingEntity, Long> {
    Optional<HoldingEntity> findBySymbolIgnoreCase(String symbol);
    List<HoldingEntity> findAllByOrderBySymbolAsc();
    void deleteBySymbolIgnoreCase(String symbol);
}
