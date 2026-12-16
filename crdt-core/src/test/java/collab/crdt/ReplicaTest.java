package collab.crdt;

import static collab.crdt.Replica.ReceiveResult.APPLIED;
import static collab.crdt.Replica.ReceiveResult.BUFFERED;
import static collab.crdt.Replica.ReceiveResult.BUFFER_FULL;
import static collab.crdt.Replica.ReceiveResult.DUPLICATE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class ReplicaTest {

    /** Bob's ID is the larger, so Bob's character comes first when counters tie. */
    private static final ReplicaId ALICE = ReplicaId.parse("7fffffff-0000-4000-8000-000000000000");
    private static final ReplicaId BOB = ReplicaId.parse("80000000-0000-4000-8000-000000000000");
    private static final ReplicaId OBSERVER =
            ReplicaId.parse("00000000-0000-4000-8000-000000000001");

    private Replica alice;
    private Replica bob;

    @BeforeEach
    void createReplicas() {
        alice = new Replica(ALICE);
        bob = new Replica(BOB);
    }

    private void bothStartWith(String text) {
        bob.receive(alice.insertLocal(0, text));
    }

    private static Replica deliver(List<? extends Operation> operations) {
        Replica replica = new Replica(OBSERVER);
        operations.forEach(replica::receive);
        return replica;
    }

    private static void assertConverged(String text, Replica... replicas) {
        for (Replica replica : replicas) {
            assertEquals(text, replica.text());
            assertEquals(replicas[0].elements(), replica.elements());
            assertEquals(0, replica.pendingCount());
        }
    }

    @Nested
    class LocalEdits {

        @Test
        void insertsAtStartMiddleAndEnd() {
            alice.insertLocal(0, "bd");
            alice.insertLocal(0, "a");
            alice.insertLocal(2, "c");
            alice.insertLocal(4, "e");
            assertEquals("abcde", alice.text());
            assertEquals(5, alice.length());
        }

        @Test
        void deleteKeepsTombstoneButDropsContent() {
            alice.insertLocal(0, "abc");
            alice.deleteLocal(1, 1);
            assertEquals("ac", alice.text());
            assertEquals(2, alice.length());
            assertEquals(new Element(new ElementId(2, ALICE), 0, true), alice.elements().get(1));
        }

        @Test
        void positionsSkipTombstones() {
            alice.insertLocal(0, "abcd");
            alice.deleteLocal(1, 2);
            alice.insertLocal(1, "X");
            alice.insertLocal(3, "Y");
            assertEquals("aXdY", alice.text());
        }

        @Test
        void deleteSendsConsecutiveIdsAsOneRange() {
            alice.insertLocal(0, "abcd");
            alice.insertLocal(2, "X");
            Delete delete = alice.deleteLocal(0, 5);
            assertEquals(List.of(
                    new IdRange(new ElementId(1, ALICE), 2),
                    new IdRange(new ElementId(5, ALICE), 1),
                    new IdRange(new ElementId(3, ALICE), 2)), delete.targets());
            assertEquals("", alice.text());
        }

        @Test
        void consecutiveCountersFromDifferentReplicasAreSeparateRanges() {
            bothStartWith("a");
            alice.receive(bob.insertLocal(1, "b"));
            assertEquals(2, alice.deleteLocal(0, 2).targets().size());
        }

        @Test
        void countsCodePointsSoSurrogatePairsStayWhole() {
            alice.insertLocal(0, "a😀b");
            assertEquals(3, alice.length());
            alice.insertLocal(2, "-");
            assertEquals("a😀-b", alice.text());
            alice.deleteLocal(1, 1);
            assertEquals("a-b", alice.text());
        }

        @Test
        void rejectsPositionsOutsideTheDocument() {
            alice.insertLocal(0, "ab");
            assertThrows(IndexOutOfBoundsException.class, () -> alice.insertLocal(3, "x"));
            assertThrows(IndexOutOfBoundsException.class, () -> alice.insertLocal(-1, "x"));
            assertThrows(IndexOutOfBoundsException.class, () -> alice.deleteLocal(1, 2));
            assertThrows(IllegalArgumentException.class, () -> alice.deleteLocal(1, 0));
            assertEquals("ab", alice.text());
        }
    }

    @Nested
    class ConcurrentEdits {

        @Test
        void samePositionInsertsFollowDescendingId() {
            bothStartWith("Hi");
            Insert fromAlice = alice.insertLocal(2, "!");
            Insert fromBob = bob.insertLocal(2, "?");
            alice.receive(fromBob);
            bob.receive(fromAlice);
            assertConverged("Hi?!", alice, bob);
        }

        @Test
        void insertBesideAConcurrentlyDeletedCharacterSurvives() {
            bothStartWith("abc");
            Delete delete = alice.deleteLocal(1, 1);
            Insert insert = bob.insertLocal(2, "X");
            alice.receive(insert);
            bob.receive(delete);
            assertConverged("aXc", alice, bob);
        }

        @Test
        void severalInsertsAroundDeletedCharactersConverge() {
            bothStartWith("abcd");
            List<Operation> fromAlice = List.of(alice.deleteLocal(1, 2), alice.insertLocal(1, "A"));
            List<Operation> fromBob = List.of(
                    bob.insertLocal(2, "B"), bob.insertLocal(4, "C"), bob.deleteLocal(1, 1));
            fromBob.forEach(alice::receive);
            fromAlice.forEach(bob::receive);
            // A and B follow different characters (a and b), and both b and c are tombstones.
            assertConverged("aABCd", alice, bob);
        }

        @Test
        void bothDeletingTheSameCharacterRemovesItOnce() {
            bothStartWith("abc");
            Delete fromAlice = alice.deleteLocal(0, 2);
            Delete fromBob = bob.deleteLocal(1, 2);
            assertEquals(APPLIED, alice.receive(fromBob));
            assertEquals(APPLIED, bob.receive(fromAlice));
            assertConverged("", alice, bob);
            assertEquals(0, alice.length());
        }

        @Test
        void clockAdvancesOnReceiveSoNewTextLandsAtTheCursor() {
            alice.receive(bob.insertLocal(0, "b"));
            bob.receive(alice.insertLocal(0, "a"));
            assertConverged("ab", alice, bob);
        }

        @Test
        void wordsTypedForwardsStayWhole() {
            List<Operation> operations = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                operations.add(alice.insertLocal(i, "cat".substring(i, i + 1)));
                operations.add(bob.insertLocal(i, "dog".substring(i, i + 1)));
            }
            assertEquals("dogcat", deliver(operations).text());
        }

        /** A known limitation of RGA, recorded so that a change in behaviour is noticed. */
        @Test
        void wordsTypedBackwardsInterleave() {
            List<Operation> operations = new ArrayList<>();
            for (int i = 2; i >= 0; i--) {
                operations.add(alice.insertLocal(0, "cat".substring(i, i + 1)));
                operations.add(bob.insertLocal(0, "dog".substring(i, i + 1)));
            }
            assertEquals("dcoagt", deliver(operations).text());
        }
    }

    @Nested
    class UnreliableDelivery {

        @Test
        void duplicatesChangeNothing() {
            Insert insert = alice.insertLocal(0, "abc");
            Delete delete = alice.deleteLocal(1, 1);
            assertEquals(APPLIED, bob.receive(insert));
            assertEquals(DUPLICATE, bob.receive(insert));
            assertEquals(APPLIED, bob.receive(delete));
            assertEquals(DUPLICATE, bob.receive(delete));
            assertEquals(DUPLICATE, bob.receive(insert));
            assertConverged("ac", alice, bob);
        }

        @Test
        void echoOfOwnOperationChangesNothing() {
            assertEquals(DUPLICATE, alice.receive(alice.insertLocal(0, "a")));
            assertEquals("a", alice.text());
        }

        @Test
        void reversedDeliveryIsBufferedAndThenReleased() {
            Insert first = alice.insertLocal(0, "a");
            Insert second = alice.insertLocal(1, "b");
            Delete delete = alice.deleteLocal(0, 2);
            Insert third = alice.insertLocal(0, "c");

            assertEquals(BUFFERED, bob.receive(delete));
            assertEquals(BUFFERED, bob.receive(second));
            assertEquals(APPLIED, bob.receive(third));
            assertEquals(2, bob.pendingCount());
            assertEquals(APPLIED, bob.receive(first));
            assertConverged("c", alice, bob);
        }

        @Test
        void deleteWaitsForEachMissingTargetInTurn() {
            bothStartWith("-");
            Insert x = alice.insertLocal(1, "x");
            Insert y = alice.insertLocal(0, "y");
            Delete delete = alice.deleteLocal(0, 3);
            assertEquals(BUFFERED, bob.receive(delete));
            bob.receive(y);
            assertEquals(1, bob.pendingCount());
            assertEquals("y-", bob.text());
            bob.receive(x);
            assertConverged("", alice, bob);
        }

        @Test
        void insertCanWaitForTheMiddleOfARun() {
            Insert run = alice.insertLocal(0, "abcd");
            Insert middle = alice.insertLocal(2, "X");
            assertEquals(BUFFERED, bob.receive(middle));
            bob.receive(run);
            assertConverged("abXcd", alice, bob);
        }

        @Test
        void duplicateOfAWaitingOperationIsNotHeldTwice() {
            alice.insertLocal(0, "a");
            Insert second = alice.insertLocal(1, "b");
            assertEquals(BUFFERED, bob.receive(second));
            assertEquals(DUPLICATE, bob.receive(second));
            assertEquals(1, bob.pendingCount());
        }

        @Test
        void fullBufferIsReportedAndRecoverableByResending() {
            List<Insert> operations = List.of(
                    alice.insertLocal(0, "a"), alice.insertLocal(1, "b"), alice.insertLocal(2, "c"));
            Replica small = new Replica(OBSERVER, 1);
            assertEquals(BUFFERED, small.receive(operations.get(1)));
            assertEquals(BUFFER_FULL, small.receive(operations.get(2)));
            operations.forEach(small::receive);
            assertConverged("abc", alice, small);
            assertThrows(IllegalArgumentException.class, () -> new Replica(OBSERVER, -1));
        }

        @Test
        void longDependencyChainDoesNotOverflowTheStack() {
            int length = Replica.DEFAULT_MAX_PENDING;
            List<Insert> operations = new ArrayList<>();
            ElementId origin = ElementId.ROOT;
            for (int i = 1; i <= length; i++) {
                ElementId id = new ElementId(i, ALICE);
                operations.add(0, new Insert(id, origin, "x"));
                origin = id;
            }
            Replica replica = deliver(operations);
            assertEquals(length, replica.length());
            assertEquals(0, replica.pendingCount());
        }

        @Test
        void longOfflineBranchMergesAfterReconnection() {
            bothStartWith("shared");
            List<Operation> online = new ArrayList<>();
            List<Operation> offline = new ArrayList<>();
            for (int i = 0; i < 50; i++) {
                online.add(alice.insertLocal(alice.length(), "o"));
                offline.add(bob.insertLocal(0, "f"));
            }
            online.add(alice.deleteLocal(0, 6));
            online.forEach(bob::receive);
            offline.forEach(alice::receive);
            assertConverged("f".repeat(50) + "o".repeat(50), alice, bob);
        }

        @Test
        void restartReplaysTheLogAndAbsorbsResends() {
            List<Operation> log = List.of(
                    alice.insertLocal(0, "hello"), alice.deleteLocal(0, 1), alice.insertLocal(0, "J"));
            Replica restarted = deliver(log);
            assertConverged("Jello", alice, restarted);
            log.forEach(operation -> assertEquals(DUPLICATE, restarted.receive(operation)));
            assertConverged("Jello", alice, restarted);
        }

        @Test
        void reusedReplicaIdIsDetectedWithoutPartialChange() {
            Insert original = alice.insertLocal(0, "ab");
            Insert clash = new Replica(ALICE).insertLocal(0, "aXc");
            bob.receive(original);
            assertThrows(IdConflictException.class, () -> bob.receive(clash));
            assertConverged("ab", alice, bob);
        }
    }

    @Test
    void acceptsWhatACorrectAuthorCouldSendAndExplainsTheRest() {
        bothStartWith("ab");
        ElementId second = new ElementId(2, ALICE);
        ElementId unknown = new ElementId(9, ALICE);
        assertEquals(Optional.empty(), bob.problemWith(alice.insertLocal(1, "xy")));
        assertEquals(Optional.empty(), bob.problemWith(alice.deleteLocal(0, 1)));

        assertProblem("unknown character 9@", new Insert(new ElementId(10, BOB), unknown, "x"));
        assertProblem("unknown character 3@", new Delete(List.of(new IdRange(second, 2))));
        assertProblem("counter 4 skips ahead", new Insert(new ElementId(4, BOB), second, "x"));
        assertProblem("reuses ID 2@", new Insert(second, new ElementId(1, ALICE), "x"));
        assertProblem("reuses ID 1@", new Insert(new ElementId(1, ALICE), ElementId.ROOT, "x"));
        assertEquals("ab", bob.text());
    }

    private void assertProblem(String expected, Operation operation) {
        String problem = bob.problemWith(operation).orElseThrow();
        assertTrue(problem.contains(expected), problem);
    }

    @Test
    void reportsItsOwnId() {
        assertEquals(ALICE, alice.id());
    }
}
