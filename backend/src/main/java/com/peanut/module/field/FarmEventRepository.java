package com.peanut.module.field;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface FarmEventRepository extends JpaRepository<FarmEvent, Long> {
    java.util.Optional<FarmEvent> findByFieldIdAndId(long fieldId, long id);

    Page<FarmEvent> findByFieldId(long fieldId, Pageable pageable);

    java.util.Optional<FarmEvent> findFirstByFieldIdAndEventTypeOrderByEventDateDescIdDesc(long fieldId, FarmEventType type);
}
