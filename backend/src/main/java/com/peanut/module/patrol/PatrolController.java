package com.peanut.module.patrol;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;

import com.peanut.common.ApiResult;
import com.peanut.module.iot.IotAccess;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/patrol")
class PatrolController {
    private final PatrolRepository repository;
    private final PatrolService patrol;
    private final PatrolImages images;
    private final IotAccess access;

    PatrolController(PatrolRepository repository, PatrolService patrol, PatrolImages images, IotAccess access) {
        this.repository = repository;
        this.patrol = patrol;
        this.images = images;
        this.access = access;
    }

    @PostMapping("/tasks")
    ApiResult<PatrolTask> create(@Valid @RequestBody PatrolService.CreateTask input,HttpServletRequest request) {
        checkField(request,input.fieldId(),true);
        return ApiResult.ok(patrol.create(input));
    }

    @GetMapping("/tasks")
    ApiResult<Page<PatrolTask>> tasks(@RequestParam(required = false) Long fieldId, Pageable page,HttpServletRequest request) {
        var actor=access.actor(request);
        if (fieldId!=null) actor.checkField(fieldId);
        return ApiResult.ok(repository.tasks(fieldId,actor.fields(),page));
    }

    @PutMapping("/tasks/{id}")
    ApiResult<PatrolTask> update(@PathVariable long id, @Valid @RequestBody PatrolService.UpdateTask input,
            HttpServletRequest request) {
        return ApiResult.ok(patrol.update(id,input,access.actor(request)));
    }

    @DeleteMapping("/tasks/{id}")
    ApiResult<Void> delete(@PathVariable long id, HttpServletRequest request) {
        patrol.delete(id,access.actor(request));
        return ApiResult.ok(null);
    }

    @PutMapping("/tasks/{id}/status")
    ApiResult<PatrolTask> status(@PathVariable long id, @RequestBody @Valid TaskStatus input,HttpServletRequest request) {
        checkField(request,patrol.task(id).fieldId(),true);
        return ApiResult.ok(patrol.setStatus(id, input.status()));
    }

    @GetMapping("/tasks/legacy-bindings")
    ApiResult<Page<PatrolRepository.LegacyBinding>> legacyBindings(
            @RequestParam(required = false) Long fieldId, Pageable page, HttpServletRequest request) {
        var actor=access.actor(request);
        actor.require(IotAccess.Role.ADMIN);
        if (fieldId!=null) actor.checkField(fieldId);
        return ApiResult.ok(repository.legacyBindings(fieldId,actor.fields(),page));
    }

    @PutMapping("/tasks/{id}/drone")
    ApiResult<PatrolTask> mapLegacyTask(@PathVariable long id, @RequestBody @Valid LegacyDrone input,
            HttpServletRequest request) {
        var actor = access.actor(request);
        actor.require(IotAccess.Role.ADMIN);
        actor.checkField(patrol.task(id).fieldId());
        return ApiResult.ok(patrol.mapLegacyTask(id, input.droneDeviceId(), actor.name()));
    }

    @PostMapping("/tasks/{id}/flights")
    ApiResult<PatrolFlight> newFlight(@PathVariable long id,HttpServletRequest request) {
        checkField(request,patrol.task(id).fieldId(),true);
        return ApiResult.ok(patrol.newFlight(id));
    }

    @GetMapping("/flights")
    ApiResult<Page<PatrolFlight>> flights(@RequestParam(required = false) Long fieldId,
            @RequestParam(defaultValue = "false") boolean ndviOnly, Pageable page,HttpServletRequest request) {
        var actor=access.actor(request);
        if (fieldId!=null) actor.checkField(fieldId);
        return ApiResult.ok(repository.flights(fieldId,ndviOnly,actor.fields(),page));
    }

    @GetMapping("/flights/{id}")
    ApiResult<PatrolFlight> flight(@PathVariable long id,HttpServletRequest request) {
        return ApiResult.ok(requireFlight(request,id,false));
    }

    @PostMapping("/flights/{id}/trigger")
    ApiResult<PatrolFlight> trigger(@PathVariable long id,HttpServletRequest request) {
        requireFlight(request,id,true);
        return ApiResult.ok(patrol.trigger(id));
    }

    @PostMapping(path = "/flights/{id}/image", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ApiResult<PatrolFlight> upload(@PathVariable long id, @RequestPart("file") MultipartFile file,HttpServletRequest request) throws IOException {
        requireFlight(request,id,true);
        return ApiResult.ok(images.attach(id, file));
    }

    @GetMapping("/flights/{id}/ndvi/tilejson")
    Map<String, Object> tileJson(@PathVariable long id,HttpServletRequest request) {
        requireFlight(request,id,false);
        return images.tileJson(id);
    }

    @GetMapping("/flights/{id}/ndvi/tiles/{z}/{x}/{y}.png")
    ResponseEntity<byte[]> tile(@PathVariable long id, @PathVariable int z, @PathVariable int x, @PathVariable int y,HttpServletRequest request) {
        requireFlight(request,id,false);
        return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG).cacheControl(CacheControl.maxAge(Duration.ofHours(1)))
                .body(images.tile(id, z, x, y));
    }

    private PatrolFlight requireFlight(HttpServletRequest request,long id,boolean write) {
        var flight=patrol.flight(id);
        checkField(request,flight.fieldId(),write);
        return flight;
    }

    private void checkField(HttpServletRequest request,long fieldId,boolean write) {
        var actor=access.actor(request);
        if (write) actor.require(IotAccess.Role.OPERATOR);
        actor.checkField(fieldId);
    }

    record TaskStatus(@NotBlank @Pattern(regexp = "active|paused") String status) {}
    record LegacyDrone(@NotNull @Positive Long droneDeviceId) {}
}
