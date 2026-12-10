package com.peanut.module.field;

import java.util.Objects;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class FarmEventService {
    private final FieldRepository fields;
    private final FarmEventRepository events;

    public FarmEventService(FieldRepository fields, FarmEventRepository events) {
        this.fields = fields;
        this.events = events;
    }

    @Transactional(readOnly = true)
    public Page<FarmEvent> list(long fieldId, Pageable pageable) {
        if (!fields.existsById(fieldId)) {
            throw FieldService.fieldNotFound(fieldId);
        }
        return events.findByFieldId(fieldId, PageRequest.of(pageable.getPageNumber(), pageable.getPageSize(),
                Sort.by(Sort.Direction.DESC, "eventDate", "id")));
    }

    @Transactional
    public FarmEvent create(long fieldId, FarmEventRequest event) {
        if (fields.lockForWrite(fieldId).isEmpty()) throw FieldService.fieldNotFound(fieldId);
        FarmEvent saved = events.save(new FarmEvent(fieldId, event));
        if (event.eventType() == FarmEventType.SOW) syncSowDate(fieldId);
        return saved;
    }

    @Transactional
    public FarmEvent update(long fieldId, long eventId, FarmEventRequest request) {
        FarmEvent event = requireEvent(fieldId, eventId);
        boolean affectsSowing = event.type() == FarmEventType.SOW || request.eventType() == FarmEventType.SOW;
        event.update(request);
        if (affectsSowing) syncSowDate(fieldId);
        return event;
    }

    @Transactional
    public void delete(long fieldId, long eventId) {
        FarmEvent event = requireEvent(fieldId, eventId);
        events.delete(event);
        if (event.type() == FarmEventType.SOW) syncSowDate(fieldId);
    }

    private void syncSowDate(long fieldId) {
        Field field = fields.findById(fieldId).orElseThrow(() -> FieldService.fieldNotFound(fieldId));
        var date = events.findFirstByFieldIdAndEventTypeOrderByEventDateDescIdDesc(fieldId,FarmEventType.SOW)
                .map(FarmEvent::date).orElse(null);
        if (!Objects.equals(field.sowDate,date)) {
            field.sowDate = date;
            if (date == null || field.calibratedStageAt != null && field.calibratedStageAt.isBefore(date)) {
                field.calibratedGrowthStage = null;
                field.calibratedStageAt = null;
            }
        }
    }

    private FarmEvent requireEvent(long fieldId, long eventId) {
        if (fields.lockForWrite(fieldId).isEmpty()) throw FieldService.fieldNotFound(fieldId);
        return events.findByFieldIdAndId(fieldId, eventId).orElseThrow(() ->
                new org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.NOT_FOUND, "该地块下没有此农事记录"));
    }
}
