package io.github.hrutishaa.smarthttp.protocol;

import io.github.hrutishaa.smarthttp.Agent;
import io.github.hrutishaa.smarthttp.model.GitObject;
import io.github.hrutishaa.smarthttp.model.ObjectId;
import io.github.hrutishaa.smarthttp.pack.PackReader;
import io.github.hrutishaa.smarthttp.pack.PackWriter;
import io.github.hrutishaa.smarthttp.pktline.Packet;
import io.github.hrutishaa.smarthttp.pktline.PktLineReader;
import io.github.hrutishaa.smarthttp.pktline.PktLineWriter;
import io.github.hrutishaa.smarthttp.store.Repository;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Protocol v1 upload-pack, which is what smart HTTP fetch used before protocol v2.
 * One POST carries every {@code want}, {@code have}, and {@code done}. The server
 * answers with {@code NAK} or {@code ACK}, then the pack, multiplexed when the
 * client asked for {@code side-band-64k}.
 */
public final class UploadPack {
    private UploadPack() {
    }

    public static List<String> capabilities(Repository repo) throws IOException {
        List<String> caps = new ArrayList<>();
        caps.add("side-band-64k");
        caps.add("ofs-delta");
        caps.add("agent=" + Agent.NAME);
        Repository.Head head = repo.readHead();
        if (head.symbolic() != null && head.target() != null) {
            caps.add("symref=HEAD:" + head.symbolic());
        }
        return caps;
    }

    public static byte[] advertise(Repository repo, boolean version1) throws IOException {
        synchronized (repo) {
            return RefAdvertiser.advertise(repo, "git-upload-pack", capabilities(repo), version1);
        }
    }

    public static byte[] respond(Repository repo, byte[] request) throws IOException {
        synchronized (repo) {
            Negotiation negotiation = parse(request);
            if (negotiation.wants.isEmpty()) {
                throw new ProtocolException("expected at least one want");
            }
            for (ObjectId want : negotiation.wants) {
                if (!repo.contains(want)) {
                    throw new ProtocolException("upload-pack: not our ref " + want.hex());
                }
            }
            Set<ObjectId> wanted = repo.closure(negotiation.wants);
            List<ObjectId> presentHaves = new ArrayList<>();
            for (ObjectId have : negotiation.haves) {
                if (repo.contains(have)) {
                    presentHaves.add(have);
                }
            }
            Set<ObjectId> already = presentHaves.isEmpty() ? Set.of() : repo.closure(presentHaves);
            Set<ObjectId> send = new LinkedHashSet<>(wanted);
            send.removeAll(already);
            List<GitObject> objects = new ArrayList<>();
            for (ObjectId id : send) {
                objects.add(repo.read(id).orElseThrow(() -> new ProtocolException("missing object " + id.hex())));
            }
            byte[] pack = PackWriter.write(objects);
            PktLineWriter writer = new PktLineWriter();
            boolean multiAck = negotiation.capabilities.contains("multi_ack")
                    || negotiation.capabilities.contains("multi_ack_detailed");
            if (!negotiation.done) {
                if (presentHaves.isEmpty()) {
                    writer.line("NAK");
                } else {
                    writer.line("ACK " + presentHaves.get(0).hex());
                }
                writer.flush();
                return writer.toByteArray();
            }
            if (multiAck && !presentHaves.isEmpty()) {
                writer.line("ACK " + presentHaves.get(0).hex());
            } else {
                writer.line("NAK");
            }
            boolean sideband = negotiation.capabilities.contains("side-band-64k")
                    || negotiation.capabilities.contains("side-band");
            if (!sideband) {
                writer.raw(pack);
                return writer.toByteArray();
            }
            int max = negotiation.capabilities.contains("side-band-64k") ? SideBand.MAX_64K_DATA : SideBand.MAX_SMALL_DATA;
            String progress = negotiation.capabilities.contains("no-progress")
                    ? null
                    : "enumerating objects: " + objects.size() + "\n";
            SideBand.write(writer, pack, progress, max);
            return writer.toByteArray();
        }
    }

    /** Pulls ACK/NAK lines off the front, then demultiplexes the pack. */
    public static byte[] readPack(byte[] response) {
        try {
            PktLineReader reader = new PktLineReader(new ByteArrayInputStream(response));
            while (true) {
                Packet packet = reader.readRequired();
                if (packet instanceof Packet.Flush) {
                    throw new ProtocolException("server ended the response before the pack");
                }
                if (!(packet instanceof Packet.Data data)) {
                    throw new ProtocolException("unexpected framing before the pack");
                }
                byte[] payload = data.payload();
                String text = PktLineReader.text(payload);
                if (text.startsWith("ERR ")) {
                    throw new ProtocolException(text.substring(4));
                }
                if (text.startsWith("ACK ") || "NAK".equals(text) || text.startsWith("ACK")) {
                    continue;
                }
                if (payload.length > 0 && payload[0] >= 1 && payload[0] <= 3) {
                    return readSideband(reader, payload);
                }
                throw new ProtocolException("unexpected upload-pack line: " + text);
            }
        } catch (java.io.IOException e) {
            throw new ProtocolException(e.getMessage(), e);
        }
    }

    private static byte[] readSideband(PktLineReader reader, byte[] first) {
        java.io.ByteArrayOutputStream pack = new java.io.ByteArrayOutputStream();
        consumeBand(pack, first);
        SideBand.Demuxed rest = SideBand.readUntilFlush(reader);
        pack.writeBytes(rest.pack());
        return pack.toByteArray();
    }

    private static void consumeBand(java.io.ByteArrayOutputStream pack, byte[] payload) {
        int band = payload[0] & 0xff;
        byte[] rest = java.util.Arrays.copyOfRange(payload, 1, payload.length);
        if (band == SideBand.PACK) {
            pack.writeBytes(rest);
        } else if (band == SideBand.ERROR) {
            throw new ProtocolException(new String(rest, java.nio.charset.StandardCharsets.UTF_8).trim());
        } else if (band != SideBand.PROGRESS) {
            throw new ProtocolException("unknown side-band " + band);
        }
    }

    static Negotiation parse(byte[] request) {
        try {
            PktLineReader reader = new PktLineReader(new ByteArrayInputStream(request));
            List<ObjectId> wants = new ArrayList<>();
            List<ObjectId> haves = new ArrayList<>();
            List<String> capabilities = new ArrayList<>();
            boolean done = false;
            boolean flushSeen = false;
            while (true) {
                Packet packet = reader.readOrNull();
                if (packet == null) {
                    break;
                }
                if (packet instanceof Packet.Flush) {
                    flushSeen = true;
                    if (done) {
                        break;
                    }
                    continue;
                }
                if (!(packet instanceof Packet.Data data)) {
                    throw new ProtocolException("unexpected framing in upload-pack request");
                }
                String line = PktLineReader.text(data);
                if (line.equals("done")) {
                    done = true;
                    continue;
                }
                if (line.startsWith("want ")) {
                    if (flushSeen) {
                        throw new ProtocolException("want after flush");
                    }
                    String[] parts = line.split(" ");
                    if (parts.length < 2) {
                        throw new ProtocolException("malformed want");
                    }
                    wants.add(ObjectId.parse(parts[1]));
                    if (capabilities.isEmpty() && parts.length > 2) {
                        capabilities = List.of(java.util.Arrays.copyOfRange(parts, 2, parts.length));
                    }
                    continue;
                }
                if (line.startsWith("have ")) {
                    String[] parts = line.split(" ");
                    if (parts.length != 2) {
                        throw new ProtocolException("malformed have");
                    }
                    haves.add(ObjectId.parse(parts[1]));
                    continue;
                }
                String verb = line.split(" ", 2)[0];
                if (verb.equals("shallow") || verb.equals("deepen") || verb.equals("deepen-since")
                        || verb.equals("deepen-not") || verb.equals("filter")) {
                    throw new ProtocolException(verb + " is not supported");
                }
                throw new ProtocolException("unexpected upload-pack command: " + line);
            }
            if (!flushSeen && !done) {
                throw new ProtocolException("upload-pack request did not end");
            }
            return new Negotiation(dedupe(wants), dedupe(haves), capabilities, done);
        } catch (java.io.IOException e) {
            throw new ProtocolException(e.getMessage(), e);
        }
    }

    private static List<ObjectId> dedupe(List<ObjectId> ids) {
        return new ArrayList<>(new LinkedHashSet<>(ids));
    }

    public static List<GitObject> objectsIn(byte[] pack, Repository repo) throws IOException {
        return PackReader.read(pack, id -> {
            try {
                return repo.read(id);
            } catch (IOException e) {
                throw new ProtocolException("could not read " + id.hex(), e);
            }
        });
    }

    record Negotiation(List<ObjectId> wants, List<ObjectId> haves, List<String> capabilities, boolean done) {
    }
}
