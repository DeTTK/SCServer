package szserver.net;

import com.google.gson.Gson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

final class StatTuningPackets {
    static final String REQUEST = "szmods.bridge.TuningRequest";
    private static final String REPLY = "szmods.bridge.TuningReply";
    private static final Gson JSON = new Gson();

    record Request(int sequence, StatTuning.Target target, UUID item, List<String> command) {}
    record Response(int sequence, boolean ok, String message, StatTuning.View view) {}

    static Request read(byte[] bytes) throws IOException {
        if (bytes.length > 8192) throw new IOException("stat_tuning_request_size");
        var input = Wire.input(bytes);
        if (input.readUnsignedByte() != 1) throw new IOException("stat_tuning_protocol");
        int sequence = input.readInt();
        int kind = input.readUnsignedByte();
        if (sequence <= 0 || kind >= StatTuning.Target.values().length) throw new IOException("stat_tuning_header");
        var target = StatTuning.Target.values()[kind];
        var args = new ArrayList<String>();
        args.add(switch (target) {
            case WEAPON -> "/itemstats";
            case ARMOR -> "/itemstats armor";
            case CHARACTER -> "/charactertune";
        });
        UUID item = null;
        if (input.readBoolean()) {
            item = new UUID(input.readLong(), input.readLong());
            args.add("patch");
            int count = input.readUnsignedByte();
            for (int i = 0; i < count; i++) {
                args.add(input.readUTF());
                args.add(input.readBoolean() ? Double.toString(input.readDouble()) : "reset");
            }
        } else args.add("show");
        if (input.available() != 0) throw new IOException("stat_tuning_request_tail");
        return new Request(sequence, target, item, List.copyOf(args));
    }

    static byte[] reply(Response reply) {
        byte[] data = JSON.toJson(reply).getBytes(StandardCharsets.UTF_8);
        return Wire.dynamic(REPLY, Wire.bytes(out -> { out.writeInt(data.length); out.write(data); }));
    }
}
