package io.github.hrutishaa.smarthttp.protocol;

import io.github.hrutishaa.smarthttp.model.ObjectId;

import java.util.List;
import java.util.Optional;

/** Refs and capabilities from {@code GET .../info/refs?service=git-upload-pack} or receive-pack. */
public record Advertisement(String service, List<String> capabilities, List<Ref> refs, String headTarget) {
    public Advertisement {
        capabilities = List.copyOf(capabilities);
        refs = List.copyOf(refs);
    }

    public Optional<ObjectId> ref(String name) {
        return refs.stream().filter(ref -> ref.name().equals(name)).map(Ref::id).findFirst();
    }

    public record Ref(ObjectId id, String name) {
    }
}
