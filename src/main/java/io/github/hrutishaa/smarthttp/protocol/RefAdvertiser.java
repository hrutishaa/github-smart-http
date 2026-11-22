package io.github.hrutishaa.smarthttp.protocol;

import io.github.hrutishaa.smarthttp.model.ObjectId;
import io.github.hrutishaa.smarthttp.pktline.Packet;
import io.github.hrutishaa.smarthttp.pktline.PktLineReader;
import io.github.hrutishaa.smarthttp.pktline.PktLineWriter;
import io.github.hrutishaa.smarthttp.store.Repository;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Shared pkt-line ref listing used by upload-pack and receive-pack advertisements. */
public final class RefAdvertiser {
    private RefAdvertiser() {
    }

    public static byte[] advertise(Repository repo, String service, List<String> capabilities, boolean version1) throws IOException {
        PktLineWriter writer = new PktLineWriter();
        writer.line("# service=" + service);
        writer.flush();
        if (version1) {
            writer.line("version 1");
        }
        writeRefs(writer, repo, String.join(" ", capabilities));
        writer.flush();
        return writer.toByteArray();
    }

    public static Advertisement parse(byte[] body, String expectedService) {
        try {
            PktLineReader reader = new PktLineReader(new ByteArrayInputStream(body));
            Packet first = reader.readRequired();
            if (!(first instanceof Packet.Data data)) {
                throw new ProtocolException("advertisement did not start with a pkt-line");
            }
            String serviceLine = PktLineReader.text(data);
            String prefix = "# service=";
            if (!serviceLine.startsWith(prefix)) {
                throw new ProtocolException("missing # service= line");
            }
            String service = serviceLine.substring(prefix.length());
            if (!service.equals(expectedService)) {
                throw new ProtocolException("expected service " + expectedService + " but got " + service);
            }
            if (!(reader.readRequired() instanceof Packet.Flush)) {
                throw new ProtocolException("service line was not followed by a flush");
            }
            List<Advertisement.Ref> refs = new ArrayList<>();
            List<String> capabilities = new ArrayList<>();
            String headTarget = null;
            boolean capsSeen = false;
            while (true) {
                Packet packet = reader.readRequired();
                if (packet instanceof Packet.Flush) {
                    break;
                }
                if (!(packet instanceof Packet.Data refData)) {
                    throw new ProtocolException("unexpected framing in ref advertisement");
                }
                byte[] payload = refData.payload();
                int nul = indexOf(payload, (byte) 0);
                String refText = PktLineReader.text(nul < 0 ? payload : Arrays.copyOf(payload, nul));
                if (refText.startsWith("version ")) {
                    continue;
                }
                if (!capsSeen && nul >= 0) {
                    capabilities = splitWords(PktLineReader.text(Arrays.copyOfRange(payload, nul + 1, payload.length)));
                    capsSeen = true;
                    for (String cap : capabilities) {
                        if (cap.startsWith("symref=HEAD:")) {
                            headTarget = cap.substring("symref=HEAD:".length());
                        }
                    }
                }
                String[] fields = refText.split(" ", 2);
                if (fields.length != 2 || fields[0].length() != 40) {
                    throw new ProtocolException("malformed ref line: " + refText);
                }
                ObjectId id = ObjectId.parse(fields[0]);
                String name = fields[1];
                if ("capabilities^{}".equals(name)) {
                    continue;
                }
                refs.add(new Advertisement.Ref(id, name));
            }
            return new Advertisement(service, capabilities, refs, headTarget);
        } catch (java.io.IOException e) {
            throw new ProtocolException(e.getMessage(), e);
        }
    }

    private static void writeRefs(PktLineWriter writer, Repository repo, String capabilities) throws IOException {
        Repository.Head head = repo.readHead();
        List<Row> rows = new ArrayList<>();
        if (head.target() != null) {
            rows.add(row(repo, "HEAD", head.target()));
            ObjectId peeled = repo.fullyPeeled(head.target());
            if (!peeled.equals(head.target())) {
                rows.add(new Row(peeled, "HEAD^{}"));
            }
        }
        for (var ref : repo.listRefs().entrySet()) {
            rows.add(row(repo, ref.getKey(), ref.getValue()));
            ObjectId peeled = repo.fullyPeeled(ref.getValue());
            if (!peeled.equals(ref.getValue())) {
                rows.add(new Row(peeled, ref.getKey() + "^{}"));
            }
        }
        if (rows.isEmpty()) {
            writeLine(writer, ObjectId.ZERO, "capabilities^{}", capabilities);
            return;
        }
        boolean first = true;
        for (Row row : rows) {
            writeLine(writer, row.id, row.name, first ? capabilities : null);
            first = false;
        }
    }

    private static Row row(Repository repo, String name, ObjectId id) {
        return new Row(id, name);
    }

    private static void writeLine(PktLineWriter writer, ObjectId id, String name, String capabilities) {
        byte[] text = (id.hex() + " " + name).getBytes(StandardCharsets.UTF_8);
        if (capabilities == null) {
            byte[] payload = Arrays.copyOf(text, text.length + 1);
            payload[payload.length - 1] = '\n';
            writer.data(payload);
            return;
        }
        byte[] caps = capabilities.getBytes(StandardCharsets.UTF_8);
        byte[] payload = new byte[text.length + 1 + caps.length + 1];
        System.arraycopy(text, 0, payload, 0, text.length);
        payload[text.length] = 0;
        System.arraycopy(caps, 0, payload, text.length + 1, caps.length);
        payload[payload.length - 1] = '\n';
        writer.data(payload);
    }

    static List<String> splitWords(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        return Arrays.stream(text.trim().split("\\s+")).filter(word -> !word.isEmpty()).toList();
    }

    private static int indexOf(byte[] data, byte needle) {
        for (int i = 0; i < data.length; i++) {
            if (data[i] == needle) {
                return i;
            }
        }
        return -1;
    }

    private record Row(ObjectId id, String name) {
    }
}
