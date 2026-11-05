package io.github.hrutishaa.smarthttp.model;

import java.util.List;

/** The fields this transport needs from a commit: the tree, the parents, and the message. */
public record CommitData(ObjectId tree, List<ObjectId> parents, String author, String committer, String message) {
    public CommitData {
        parents = List.copyOf(parents);
    }
}
