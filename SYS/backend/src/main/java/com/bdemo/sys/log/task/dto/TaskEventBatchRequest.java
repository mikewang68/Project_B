package com.bdemo.sys.log.task.dto;

import java.util.List;

public class TaskEventBatchRequest {
    private List<TaskEventItemRequest> events;

    public List<TaskEventItemRequest> getEvents() { return events; }
    public void setEvents(List<TaskEventItemRequest> events) { this.events = events; }
}
