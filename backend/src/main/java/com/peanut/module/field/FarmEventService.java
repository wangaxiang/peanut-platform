package com.peanut.module.field;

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
        Field field = fields.findById(fieldId).orElseThrow(() -> FieldService.fieldNotFound(fieldId));
        if (field.sowDate == null && event.eventType() == FarmEventType.SOW) {
            field.sowDate = event.eventDate();
        }
        return events.save(new FarmEvent(fieldId, event));
    }

    @Transactional
    public FarmEvent update(long fieldId, long eventId, FarmEventRequest request) {
        FarmEvent event = requireEvent(fieldId, eventId);
        event.update(request);
        return event;
    }

    @Transactional
    public void delete(long fieldId, long eventId) {
        events.delete(requireEvent(fieldId, eventId));
    }

    private FarmEvent requireEvent(long fieldId, long eventId) {
        if (fields.lockForWrite(fieldId).isEmpty()) throw FieldService.fieldNotFound(fieldId);
        return events.findByFieldIdAndId(fieldId, eventId).orElseThrow(() ->
                new org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.NOT_FOUND, "该地块下没有此农事记录"));
    }
}
