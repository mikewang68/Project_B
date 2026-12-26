package com.bproject.ehm.processflow.ports;

import com.bproject.ehm.processflow.application.ProcessCheck.Result;
import java.util.List;
import java.util.Optional;

/** Local append-only storage, bound to the current authenticated project/region. */
public interface ProcessCheckRepository {
    record Stored(String fingerprint, Result result, int version) {}
    Optional<Stored> find(String key);
    List<Stored> recent(String prefix, int limit);
    void append(String key, Stored value);
}
