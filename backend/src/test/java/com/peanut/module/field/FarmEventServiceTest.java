package com.peanut.module.field;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class FarmEventServiceTest {
    private final FieldRepository fields=mock(FieldRepository.class);
    private final FarmEventRepository events=mock(FarmEventRepository.class);
    private final FarmEventService service=new FarmEventService(fields,events);

    @Test
    void synchronizesTheLatestSowingRecordOnCreateUpdateAndDelete() {
        long id=1, eventId=2;
        var field=new Field();
        LocalDate prior=LocalDate.of(2026,5,1);
        var old=new FarmEvent(id,request(FarmEventType.SOW,prior));
        var sow=new FarmEvent(id,request(FarmEventType.SOW,prior.plusDays(1)));
        when(fields.lockForWrite(id)).thenReturn(List.of(id));
        when(fields.findById(id)).thenReturn(Optional.of(field));
        when(events.findByFieldIdAndId(id,eventId)).thenReturn(Optional.of(sow));
        when(events.findFirstByFieldIdAndEventTypeOrderByEventDateDescIdDesc(id,FarmEventType.SOW))
                .thenReturn(Optional.of(sow),Optional.of(sow),Optional.of(old),Optional.empty());

        service.create(id,request(FarmEventType.SOW,prior.plusDays(1)));
        assertThat(field.sowDate).isEqualTo(prior.plusDays(1));
        service.update(id,eventId,request(FarmEventType.SOW,prior.plusDays(2)));
        assertThat(field.sowDate).isEqualTo(prior.plusDays(2));
        service.delete(id,eventId);
        assertThat(field.sowDate).isEqualTo(prior);
        when(events.findByFieldIdAndId(id,eventId)).thenReturn(Optional.of(old));
        service.update(id,eventId,request(FarmEventType.INSPECT,prior));
        assertThat(field.sowDate).isNull();
        verify(fields,times(4)).lockForWrite(id);
    }

    private static FarmEventRequest request(FarmEventType type,LocalDate date) {
        return new FarmEventRequest(type,date,null,null,null,null);
    }
}
