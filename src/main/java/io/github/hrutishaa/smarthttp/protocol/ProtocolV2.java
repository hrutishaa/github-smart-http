package io.github.hrutishaa.smarthttp.protocol;

import io.github.hrutishaa.smarthttp.Agent;
import io.github.hrutishaa.smarthttp.model.ObjectId;
import io.github.hrutishaa.smarthttp.model.GitObject;
import io.github.hrutishaa.smarthttp.pack.PackWriter;
import io.github.hrutishaa.smarthttp.pktline.Packet;
import io.github.hrutishaa.smarthttp.pktline.PktLineReader;
import io.github.hrutishaa.smarthttp.pktline.PktLineWriter;
import io.github.hrutishaa.smarthttp.store.Repository;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Protocol v2 over smart HTTP. The info/refs body is a capability list that
 * starts with {@code version 2} (no {@code # service=} line; git 2.43 does the
 * same). A later POST selects {@code ls-refs} or {@code fetch}.
 */
public final class ProtocolV2 {
    private ProtocolV2() {
    }

    public static byte[] advertise() {
        PktLineWriter writer = new PktLineWriter();
        writer.line("version 2");
        writer.line("agent=" + Agent.NAME);
        writer.line("ls-refs=unborn");
        writer.line("fetch");
        writer.line("server-option");
        writer.line("object-format=sha1");
        writer.flush();
        return writer.toByteArray();
    }

    public static byte[] respond(Repository repo, byte[] request) throws java.io.IOException {
        synchronized (repo) {
            Command command = parse(request);
            for (String line : command.prelude) {
                if (line.startsWith("object-format=") && !line.equals("object-format=sha1")) {
                    throw new ProtocolException("only object-format=sha1 is supported");
                }
            }
            if (command.name == null) {
                PktLineWriter writer = new PktLineWriter();
                writer.flush();
                return writer.toByteArray();
            }
            return switch (command.name) {
                case "ls-refs" -> lsRefs(repo, command.args);
                case "fetch" -> fetch(repo, command.args);
                default -> throw new ProtocolException("unsupported command " + command.name);
            };
        }
    }

    private static byte[] lsRefs(Repository repo, List<String> args) throws java.io.IOException {
        boolean symrefs = args.contains("symrefs");
        boolean unborn = args.contains("unborn");
        boolean peel = args.contains("peel");
        List<String> prefixes = new ArrayList<>();
        for (String arg : args) {
            if (arg.startsWith("ref-prefix ")) {
                prefixes.add(arg.substring("ref-prefix ".length()));
            }
        }
        PktLineWriter writer = new PktLineWriter();
        Repository.Head head = repo.readHead();
        if (matches("HEAD", prefixes)) {
            if (head.target() != null) {
                writer.line(refLine(head.target(), "HEAD", symrefs ? head.symbolic() : null,
                        peel ? repo.fullyPeeled(head.target()) : head.target()));
            } else if (unborn && head.symbolic() != null) {
                writer.line("unborn HEAD symref-target:" + head.symbolic());
            }
        }
        for (var ref : repo.listRefs().entrySet()) {
            if (!matches(ref.getKey(), prefixes)) {
                continue;
            }
            ObjectId peeled = peel ? repo.fullyPeeled(ref.getValue()) : ref.getValue();
            writer.line(refLine(ref.getValue(), ref.getKey(), null, peeled));
        }
        writer.flush();
        return writer.toByteArray();
    }

    private static String refLine(ObjectId id, String name, String symref, ObjectId peeled) {
        StringBuilder line = new StringBuilder().append(id.hex()).append(' ').append(name);
        if (symref != null) {
            line.append(" symref-target:").append(symref);
        }
        if (peeled != null && !peeled.equals(id)) {
            line.append(" peeled:").append(peeled.hex());
        }
        return line.toString();
    }

    private static boolean matches(String name, List<String> prefixes) {
        if (prefixes.isEmpty()) {
            return true;
        }
        for (String prefix : prefixes) {
            if (name.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static byte[] fetch(Repository repo, List<String> args) throws java.io.IOException {
        List<ObjectId> wants = new ArrayList<>();
        List<ObjectId> haves = new ArrayList<>();
        boolean done = false;
        boolean noProgress = false;
        boolean sidebandAll = false;
        for (String arg : args) {
            if (arg.startsWith("want ")) {
                wants.add(ObjectId.parse(arg.substring(5).trim()));
            } else if (arg.startsWith("have ")) {
                haves.add(ObjectId.parse(arg.substring(5).trim()));
            } else if (arg.equals("done")) {
                done = true;
            } else if (arg.equals("no-progress")) {
                noProgress = true;
            } else if (arg.equals("sideband-all")) {
                sidebandAll = true;
            } else if (arg.startsWith("shallow ") || arg.startsWith("deepen") || arg.startsWith("filter ")
                    || arg.startsWith("want-ref ")) {
                throw new ProtocolException(arg.split(" ", 2)[0] + " is not supported");
            }
        }
        if (wants.isEmpty()) {
            throw new ProtocolException("fetch expected at least one want");
        }
        for (ObjectId want : wants) {
            if (!repo.contains(want)) {
                throw new ProtocolException("upload-pack: not our ref " + want.hex());
            }
        }
        List<ObjectId> presentHaves = new ArrayList<>();
        for (ObjectId have : haves) {
            if (repo.contains(have)) {
                presentHaves.add(have);
            }
        }
        Set<ObjectId> send = new LinkedHashSet<>(repo.closure(wants));
        if (!presentHaves.isEmpty()) {
            send.removeAll(repo.closure(presentHaves));
        }
        List<GitObject> objects = new ArrayList<>();
        for (ObjectId id : send) {
            objects.add(repo.read(id).orElseThrow(() -> new ProtocolException("missing object " + id.hex())));
        }
        byte[] pack = PackWriter.write(objects);
        PktLineWriter writer = new PktLineWriter();
        if (!done) {
            writer.line("acknowledgments");
            if (presentHaves.isEmpty()) {
                writer.line("NAK");
            } else {
                for (ObjectId have : presentHaves) {
                    writer.line("ACK " + have.hex());
                }
            }
            writer.line("ready");
            writer.delim();
        }
        String progress = noProgress ? null : "enumerating objects: " + objects.size() + "\n";
        if (sidebandAll) {
            byte[] header = ("packfile\n").getBytes(StandardCharsets.UTF_8);
            byte[] payload = new byte[1 + header.length];
            payload[0] = SideBand.PACK;
            System.arraycopy(header, 0, payload, 1, header.length);
            writer.data(payload);
        } else {
            writer.line("packfile");
        }
        SideBand.write(writer, pack, progress, SideBand.MAX_64K_DATA);
        return writer.toByteArray();
    }

    private static Command parse(byte[] request) {
        try {
            PktLineReader reader = new PktLineReader(new ByteArrayInputStream(request));
            List<String> prelude = new ArrayList<>();
            List<String> args = new ArrayList<>();
            boolean inArgs = false;
            while (true) {
                Packet packet = reader.readOrNull();
                if (packet == null || packet instanceof Packet.Flush) {
                    break;
                }
                if (packet instanceof Packet.Delim) {
                    inArgs = true;
                    continue;
                }
                if (!(packet instanceof Packet.Data data)) {
                    throw new ProtocolException("unexpected framing in protocol v2 request");
                }
                String line = PktLineReader.text(data);
                if (inArgs) {
                    args.add(line);
                } else {
                    prelude.add(line);
                }
            }
            String name = null;
            for (String line : prelude) {
                if (line.startsWith("command=")) {
                    name = line.substring("command=".length());
                }
            }
            return new Command(name, prelude, args);
        } catch (java.io.IOException e) {
            throw new ProtocolException(e.getMessage(), e);
        }
    }

    private record Command(String name, List<String> prelude, List<String> args) {
    }
}
