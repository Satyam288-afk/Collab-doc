package collab.server.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import collab.crdt.Delete;
import collab.crdt.ElementId;
import collab.crdt.IdRange;
import collab.crdt.Insert;
import collab.crdt.ReplicaId;
import collab.server.log.ClientOperation;
import collab.server.log.LoggedOperation;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class MessageCodecTest {

    private static final String A_TEXT = "7fffffff-0000-4000-8000-000000000000";
    private static final String B_TEXT = "80000000-0000-4000-8000-000000000000";
    private static final ReplicaId A = ReplicaId.parse(A_TEXT);
    private static final ReplicaId B = ReplicaId.parse(B_TEXT);

    private static final List<ClientOperation> OPERATIONS = List.of(
            new ClientOperation(A, 7, new Insert(new ElementId(3, A), ElementId.ROOT, "hé😀")),
            new ClientOperation(B, 1, new Insert(new ElementId(6, B), new ElementId(5, A), "x")),
            new ClientOperation(B, 2, new Delete(List.of(
                    new IdRange(new ElementId(3, A), 2), new IdRange(new ElementId(6, B), 1)))));
    private static final String BODY = "\"replicas\":[\"" + A_TEXT + "\",\"" + B_TEXT + "\"],\"ops\":["
            + "{\"by\":0,\"seq\":7,\"type\":\"insert\",\"id\":[3,0],\"origin\":null,\"text\":\"hé😀\"},"
            + "{\"by\":1,\"seq\":1,\"type\":\"insert\",\"id\":[6,1],\"origin\":[5,0],\"text\":\"x\"},"
            + "{\"by\":1,\"seq\":2,\"type\":\"delete\",\"ranges\":[[3,0,2],[6,1,1]]}]}";

    @Test
    void serverMessagesHaveTheDocumentedForm() {
        List<LoggedOperation> logged = List.of(new LoggedOperation(41, OPERATIONS.get(0)),
                new LoggedOperation(42, OPERATIONS.get(1)), new LoggedOperation(43, OPERATIONS.get(2)));
        assertEquals("{\"type\":\"ops\",\"from\":41," + BODY, MessageCodec.operations(logged));
        assertEquals("{\"type\":\"ready\",\"seq\":43,\"epoch\":1}", MessageCodec.ready(43, 1));
        assertEquals("{\"type\":\"progress\",\"replica\":\"" + A_TEXT + "\",\"clientSeq\":7}",
                MessageCodec.progress(A, 7));
    }

    @Test
    void readsEveryClientMessage() throws ProtocolException {
        assertEquals(new ClientMessage.Submit(OPERATIONS), MessageCodec.read("{\"type\":\"ops\"," + BODY));
        assertEquals(new ClientMessage.Ping(), MessageCodec.read("{\"type\":\"ping\"}"));
        assertEquals(new ClientMessage.Hello("t", 0, 0),
                MessageCodec.read("{\"type\":\"hello\",\"protocol\":1,\"token\":\"t\",\"cursor\":0}"));
        assertEquals(new ClientMessage.Hello("t", 9, 2), MessageCodec.read(
                "{\"type\":\"hello\",\"protocol\":1,\"token\":\"t\",\"cursor\":9,\"epoch\":2}"));
    }

    @Test
    void presenceIsReadAndPassedOnWithTheSession() throws ProtocolException {
        String sent = "{\"type\":\"presence\",\"name\":\" Asha \",\"replica\":\"" + A_TEXT
                + "\",\"anchor\":null,\"head\":[3,\"" + B_TEXT + "\"]}";
        ClientMessage.Presence presence = new ClientMessage.Presence(
                "Asha", A, null, new ElementId(3, B));
        assertEquals(presence, MessageCodec.read(sent));
        assertEquals("{\"type\":\"presence\",\"session\":\"s1\",\"name\":\"Asha\",\"replica\":\""
                + A_TEXT + "\",\"anchor\":null,\"head\":[3,\"" + B_TEXT + "\"]}",
                MessageCodec.presence("s1", presence));
        String gone = MessageCodec.presenceGone("s1");
        assertEquals("{\"type\":\"presence\",\"session\":\"s1\",\"gone\":true}", gone);
        assertTrue(MessageCodec.isPresenceGone(gone));
        assertFalse(MessageCodec.isPresenceGone(MessageCodec.presence("s1", presence)));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"type\":\"presence\",\"replica\":\"" + A_TEXT + "\",\"anchor\":null,\"head\":null}",
        "{\"type\":\"presence\",\"name\":\"xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx\",\"replica\":\"" + A_TEXT
                + "\",\"anchor\":null,\"head\":null}",
        "{\"type\":\"presence\",\"name\":\"a\",\"replica\":\"x\",\"anchor\":null,\"head\":null}",
        "{\"type\":\"presence\",\"name\":\"a\",\"replica\":\"" + A_TEXT + "\",\"head\":null}",
        "{\"type\":\"presence\",\"name\":\"a\",\"replica\":\"" + A_TEXT
                + "\",\"anchor\":[1],\"head\":null}",
        "{\"type\":\"presence\",\"name\":\"a\",\"replica\":\"" + A_TEXT
                + "\",\"anchor\":[1,0],\"head\":null}",
        "{\"type\":\"presence\",\"name\":\"a\",\"replica\":\"" + A_TEXT
                + "\",\"anchor\":[-1,\"" + A_TEXT + "\"],\"head\":null}"
    })
    void malformedPresenceIsRejected(String text) {
        assertThrows(ProtocolException.class, () -> MessageCodec.read(text));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "", "null", "[]", "1", "{", "{}", "{\"type\":5}", "{\"type\":\"other\"}",
        "{\"type\":\"hello\",\"protocol\":2,\"token\":\"t\",\"cursor\":0}",
        "{\"type\":\"hello\",\"protocol\":1,\"cursor\":0}",
        "{\"type\":\"hello\",\"protocol\":1,\"token\":\"t\",\"cursor\":-1}",
        "{\"type\":\"hello\",\"protocol\":1,\"token\":\"t\",\"cursor\":1.5}",
        "{\"type\":\"hello\",\"protocol\":1,\"token\":\"t\",\"cursor\":5}",
        "{\"type\":\"hello\",\"protocol\":1,\"token\":\"t\",\"cursor\":99999999999999999999}",
        "{\"type\":\"ops\"}",
        "{\"type\":\"ops\",\"replicas\":[\"x\"],\"ops\":[]}",
        "{\"type\":\"ops\",\"replicas\":[],\"ops\":[5]}"
    })
    void malformedMessagesAreRejected(String text) {
        assertThrows(ProtocolException.class, () -> MessageCodec.read(text));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"by\":1,\"seq\":1,\"type\":\"insert\",\"id\":[1,0],\"origin\":null,\"text\":\"a\"}",
        "{\"by\":0,\"seq\":0,\"type\":\"insert\",\"id\":[1,0],\"origin\":null,\"text\":\"a\"}",
        "{\"by\":0,\"seq\":1,\"type\":\"insert\",\"id\":[1,0],\"text\":\"a\"}",
        "{\"by\":0,\"seq\":1,\"type\":\"insert\",\"id\":[1,0],\"origin\":null,\"text\":\"\"}",
        "{\"by\":0,\"seq\":1,\"type\":\"insert\",\"id\":[1,0],\"origin\":null,\"text\":\"\\ud83d\"}",
        "{\"by\":0,\"seq\":1,\"type\":\"insert\",\"id\":[1],\"origin\":null,\"text\":\"a\"}",
        "{\"by\":0,\"seq\":1,\"type\":\"insert\",\"id\":[9007199254740992,0],\"origin\":null,\"text\":\"a\"}",
        "{\"by\":0,\"seq\":1,\"type\":\"insert\",\"id\":[1,0],\"origin\":[1,0],\"text\":\"a\"}",
        "{\"by\":0,\"seq\":1,\"type\":\"delete\",\"ranges\":[]}",
        "{\"by\":0,\"seq\":1,\"type\":\"delete\",\"ranges\":[[1,0,0]]}",
        "{\"by\":0,\"seq\":1,\"type\":\"delete\",\"ranges\":[[1,0,4294967297]]}",
        "{\"by\":0,\"seq\":1,\"type\":\"move\"}"
    })
    void invalidOperationsAreRejected(String operation) {
        assertThrows(ProtocolException.class, () -> MessageCodec.read(
                "{\"type\":\"ops\",\"replicas\":[\"" + A_TEXT + "\"],\"ops\":[" + operation + "]}"));
    }
}
