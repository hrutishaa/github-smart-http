package io.github.hrutishaa.smarthttp.protocol;

import io.github.hrutishaa.smarthttp.Agent;
import io.github.hrutishaa.smarthttp.model.GitObject;
import io.github.hrutishaa.smarthttp.model.ObjectId;
import io.github.hrutishaa.smarthttp.model.RefName;
import io.github.hrutishaa.smarthttp.pack.PackReader;
import io.github.hrutishaa.smarthttp.pktline.Packet;
import io.github.hrutishaa.smarthttp.pktline.PktLineReader;
import io.github.hrutishaa.smarthttp.pktline.PktLineWriter;
import io.github.hrutishaa.smarthttp.store.Repository;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * Protocol v1 receive-pack. Git 2.43 still pushes this way over HTTP, including
 * when {@code protocol.version=2} is set for fetch. Commands are pkt-lines, then
 * a flush, then a raw pack. {@code report-status} comes back as pkt-lines.
 */
public final class ReceivePack {
    private ReceivePack() {
    }

    public static List<String> capabilities() {
        return List.of(
                "report-status",
                "delete-refs",
                "ofs-delta",
                "atomic",
                "agent=" + Agent.NAME);
    }

    public static byte[] advertise(Repository repo) throws IOException {
        synchronized (repo) {
            return RefAdvertiser.advertise(repo, "git-receive-pack", capabilities(), false);
        }
    }

    public static byte[] respond(Repository repo, byte[] request) throws IOException {
        synchronized (repo) {
            Parsed parsed = parse(request);
            boolean report = parsed.capabilities.contains("report-status");
            if (parsed.commands.isEmpty()) {
                throw new ProtocolException("expected at least one command");
            }
            boolean deletesOnly = parsed.commands.stream().allMatch(command -> command.newId().isZero());
            if (deletesOnly && parsed.pack.length > 0) {
                throw new ProtocolException("delete-only push included a pack");
            }
            if (!deletesOnly && parsed.pack.length == 0) {
                throw new ProtocolException("expected a packfile");
            }
            if (!deletesOnly) {
                try {
                    List<GitObject> objects = PackReader.read(parsed.pack, id -> {
                        try {
                            return repo.read(id);
                        } catch (IOException e) {
                            throw new ProtocolException("could not read " + id.hex(), e);
                        }
                    });
                    for (GitObject object : objects) {
                        repo.put(object.type(), object.content());
                    }
                } catch (RuntimeException e) {
                    return report(report, unpackMessage(e), parsed.commands.stream()
                            .map(command -> new Status(command.name(), false, "unpacker error"))
                            .toList());
                }
            }
            boolean allowDelete = parsed.capabilities.contains("delete-refs");
            boolean atomic = parsed.capabilities.contains("atomic");
            List<Status> planned = new ArrayList<>();
            boolean anyFailure = false;
            for (Command command : parsed.commands) {
                String error = validate(repo, command, allowDelete);
                if (error != null) {
                    anyFailure = true;
                }
                planned.add(new Status(command.name(), error == null, error == null ? "" : error));
            }
            if (anyFailure && atomic) {
                List<Status> failed = new ArrayList<>();
                for (Status status : planned) {
                    if (status.ok()) {
                        failed.add(new Status(status.name(), false, "atomic push failure"));
                    } else {
                        failed.add(status);
                    }
                }
                planned = failed;
            } else {
                for (int i = 0; i < planned.size(); i++) {
                    if (planned.get(i).ok()) {
                        apply(repo, parsed.commands.get(i));
                    }
                }
            }
            return report(report, "ok", planned);
        }
    }

    public static Report readReport(byte[] body) {
        if (body.length == 0) {
            throw new ProtocolException("server sent an empty receive-pack report");
        }
        try {
            PktLineReader reader = new PktLineReader(new ByteArrayInputStream(body));
            List<Packet> packets = reader.readUntilFlush();
            if (packets.isEmpty() || !(packets.get(0) instanceof Packet.Data first)) {
                throw new ProtocolException("report-status did not start with unpack");
            }
            String unpackLine = PktLineReader.text(first);
            if (!unpackLine.startsWith("unpack ")) {
                throw new ProtocolException("expected unpack status, got " + unpackLine);
            }
            String unpack = unpackLine.substring("unpack ".length());
            List<Report.Ref> refs = new ArrayList<>();
            for (int i = 1; i < packets.size(); i++) {
                if (!(packets.get(i) instanceof Packet.Data data)) {
                    throw new ProtocolException("unexpected framing in report-status");
                }
                String line = PktLineReader.text(data);
                if (line.startsWith("ERR ")) {
                    throw new ProtocolException(line.substring(4));
                }
                if (line.startsWith("ok ")) {
                    refs.add(new Report.Ref(line.substring(3).trim(), true, ""));
                } else if (line.startsWith("ng ")) {
                    String rest = line.substring(3);
                    int space = rest.indexOf(' ');
                    String name = space < 0 ? rest : rest.substring(0, space);
                    String message = space < 0 ? "" : rest.substring(space + 1);
                    refs.add(new Report.Ref(name, false, message));
                } else {
                    throw new ProtocolException("unexpected report line: " + line);
                }
            }
            return new Report(unpack, refs);
        } catch (java.io.IOException e) {
            throw new ProtocolException(e.getMessage(), e);
        }
    }

    private static byte[] report(boolean enabled, String unpack, List<Status> refs) {
        if (!enabled) {
            return new byte[0];
        }
        PktLineWriter writer = new PktLineWriter();
        writer.line("unpack " + unpack.replace('\n', ' '));
        for (Status status : refs) {
            if (status.ok()) {
                writer.line("ok " + status.name());
            } else {
                writer.line("ng " + status.name() + " " + status.message());
            }
        }
        writer.flush();
        return writer.toByteArray();
    }

    private static String validate(Repository repo, Command command, boolean allowDelete) throws IOException {
        if (!RefName.isValid(command.name())) {
            return "invalid refname";
        }
        Optional<ObjectId> current = repo.resolveRef(command.name());
        if (command.newId().isZero()) {
            if (!allowDelete) {
                return "delete not supported";
            }
            if (current.isEmpty() || !current.get().equals(command.oldId())) {
                return "failed to lock";
            }
            return null;
        }
        if (!repo.contains(command.newId())) {
            return "missing object";
        }
        Optional<GitObject> target = repo.read(command.newId());
        if (command.name().startsWith("refs/heads/") && (target.isEmpty() || !"commit".equals(target.get().type()))) {
            return "not a commit";
        }
        if (command.oldId().isZero()) {
            return current.isPresent() ? "failed to lock" : null;
        }
        if (current.isEmpty() || !current.get().equals(command.oldId())) {
            return "failed to lock";
        }
        if (command.oldId().equals(command.newId())) {
            return null;
        }
        if (command.name().startsWith("refs/tags/")) {
            return "non-fast-forward";
        }
        Optional<GitObject> previous = repo.read(command.oldId());
        if (target.isPresent() && previous.isPresent()
                && "commit".equals(target.get().type())
                && "commit".equals(previous.get().type())) {
            return repo.isAncestor(command.oldId(), command.newId()) ? null : "non-fast-forward";
        }
        return "non-fast-forward";
    }

    private static void apply(Repository repo, Command command) throws IOException {
        if (command.newId().isZero()) {
            repo.deleteRef(command.name());
        } else {
            repo.updateRef(command.name(), command.newId());
        }
    }

    private static Parsed parse(byte[] request) throws IOException {
        ByteArrayInputStream in = new ByteArrayInputStream(request);
        PktLineReader reader = new PktLineReader(in);
        List<Packet> packets = reader.readUntilFlush();
        byte[] pack = in.readAllBytes();
        List<Command> commands = new ArrayList<>();
        List<String> capabilities = new ArrayList<>();
        for (int i = 0; i < packets.size(); i++) {
            if (!(packets.get(i) instanceof Packet.Data data)) {
                throw new ProtocolException("unexpected framing in receive-pack command");
            }
            byte[] payload = stripTrailingLf(data.payload());
            int nul = indexOf(payload, (byte) 0);
            String commandText;
            if (nul >= 0) {
                commandText = new String(payload, 0, nul, java.nio.charset.StandardCharsets.UTF_8);
                if (i == 0) {
                    capabilities = RefAdvertiser.splitWords(new String(payload, nul + 1, payload.length - nul - 1,
                            java.nio.charset.StandardCharsets.UTF_8));
                }
            } else {
                commandText = new String(payload, java.nio.charset.StandardCharsets.UTF_8);
            }
            String[] fields = commandText.split(" ");
            if (fields.length != 3 || fields[0].length() != 40 || fields[1].length() != 40) {
                throw new ProtocolException("malformed receive-pack command: " + commandText);
            }
            commands.add(new Command(ObjectId.parse(fields[0]), ObjectId.parse(fields[1]), fields[2]));
        }
        return new Parsed(commands, capabilities, pack);
    }

    private static byte[] stripTrailingLf(byte[] payload) {
        if (payload.length > 0 && payload[payload.length - 1] == '\n') {
            return Arrays.copyOf(payload, payload.length - 1);
        }
        return payload;
    }

    private static String unpackMessage(RuntimeException error) {
        String message = error.getMessage() == null ? "unpacker error" : error.getMessage();
        message = message.replace('\n', ' ').trim();
        if (message.isEmpty() || message.equals("ok")) {
            return "unpacker error";
        }
        return message;
    }

    private static int indexOf(byte[] data, byte needle) {
        for (int i = 0; i < data.length; i++) {
            if (data[i] == needle) {
                return i;
            }
        }
        return -1;
    }

    public record Command(ObjectId oldId, ObjectId newId, String name) {
    }

    public record Report(String unpack, List<Ref> refs) {
        public Report {
            refs = List.copyOf(refs);
        }

        public boolean ok() {
            return "ok".equals(unpack) && refs.stream().allMatch(Ref::ok);
        }

        public record Ref(String name, boolean ok, String message) {
        }
    }

    private record Parsed(List<Command> commands, List<String> capabilities, byte[] pack) {
    }

    private record Status(String name, boolean ok, String message) {
    }
}
