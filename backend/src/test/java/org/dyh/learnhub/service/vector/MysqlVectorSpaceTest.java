package org.dyh.learnhub.service.vector;

import org.dyh.learnhub.ai.EmbeddingClient;
import org.dyh.learnhub.entity.KbChunk;
import org.dyh.learnhub.mapper.KbChunkMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MysqlVectorSpaceTest {
    private final KbChunkMapper mapper = mock(KbChunkMapper.class);
    private final MysqlVectorStore store = new MysqlVectorStore(mapper);

    private KbChunk row(long id, String space, float... vector) {
        KbChunk row = new KbChunk();
        row.setId(id); row.setSourceId(id); row.setSourceType("note"); row.setModel("same-model");
        row.setEmbeddingSpace(space); row.setDim(vector.length); row.setVec(EmbeddingClient.toBytes(vector));
        return row;
    }

    @Test void sameModelAndDimensionAtDifferentEndpointsNeverMix() {
        String a = EmbeddingClient.Snapshot.of("same-model", "http://a.test/v1", "custom", null).spaceFingerprint();
        String b = EmbeddingClient.Snapshot.of("same-model", "http://b.test/v1", "custom", null).spaceFingerprint();
        when(mapper.loadAll()).thenReturn(List.of(row(1, a, 1, 0), row(2, b, 1, 0), row(3, null, 1, 0)));
        assertEquals(List.of(1L), store.search(a, new float[]{1, 0}, 10).stream().map(VectorStore.VecHit::id).toList());
        assertEquals(List.of(2L), store.search(b, new float[]{1, 0}, 10).stream().map(VectorStore.VecHit::id).toList());
    }

    @Test void legacyAndMalformedVectorsDoNotMakeAnIndexAvailable() {
        String space = "a".repeat(64);
        KbChunk broken = row(2, space, 1, 0); broken.setVec(new byte[3]);
        when(mapper.loadAll()).thenReturn(List.of(row(1, null, 1, 0), broken));
        assertFalse(store.hasVectors(space));
        assertTrue(store.search(space, new float[]{1, 0}, 10).isEmpty());
        assertTrue(store.search(null, new float[]{1, 0}, 10).isEmpty());
    }

    @Test void dimensionAndNonFiniteVectorsAreExcluded() {
        String space = "a".repeat(64);
        when(mapper.loadAll()).thenReturn(List.of(row(1, space, 1, 0, 0), row(2, space, Float.NaN, 0), row(3, space, 1, 0)));
        assertEquals(List.of(3L), store.search(space, new float[]{1, 0}, 10).stream().map(VectorStore.VecHit::id).toList());
    }

    @Test void cachedNormsKeepTheExactScoresAndRowOrderIncludingZeroAndInvalidVectors() {
        String space = "a".repeat(64);
        float[] query = {0.75f, -0.32f, 0.13f, Float.MIN_NORMAL};
        float[] first = {0.12f, -0.25f, -0.89f, Float.MAX_VALUE};
        float[] zero = {0, -0.0f, 0, 0};
        float[] invalid = {Float.POSITIVE_INFINITY, 0, 0, 0};
        float[] last = {0.75f, -0.32f, 0.13f, Float.MIN_NORMAL};
        when(mapper.cacheFingerprint()).thenReturn("stable");
        when(mapper.loadAll()).thenReturn(List.of(row(8, space, first), row(2, space, zero),
                row(4, space, invalid), row(1, space, last)));

        var hits = store.search(space, query, 1);
        assertEquals(List.of(8L, 2L, 1L), hits.stream().map(VectorStore.VecHit::id).toList());
        assertEquals(EmbeddingClient.cosine(query, first), hits.get(0).score());
        assertEquals(EmbeddingClient.cosine(query, zero), hits.get(1).score());
        assertEquals(EmbeddingClient.cosine(query, last), hits.get(2).score());
        assertEquals(List.of(0d, 0d, EmbeddingClient.cosine(zero, invalid), 0d),
                store.search(space, zero, 1).stream().map(VectorStore.VecHit::score).toList());
        verify(mapper).loadAll();
    }

    @Test void explicitInvalidationRefreshesVectorNormsEvenWithTheSameFingerprint() {
        String space = "a".repeat(64);
        float[] query = {1, 2};
        float[] replacement = {100, -10};
        when(mapper.cacheFingerprint()).thenReturn("stable");
        when(mapper.loadAll()).thenReturn(List.of(row(1, space, query)), List.of(row(1, space, replacement)));

        assertEquals(EmbeddingClient.cosine(query, query), store.search(space, query, 1).getFirst().score());
        store.replaceSource(space, "note", 1L, List.of());
        assertEquals(EmbeddingClient.cosine(query, replacement), store.search(space, query, 1).getFirst().score());
        verify(mapper, times(2)).loadAll();
    }

    @Test void cacheRefreshesWhenSpaceChangesWithoutScaleChanging() {
        String a = "a".repeat(64), b = "b".repeat(64);
        when(mapper.cacheFingerprint()).thenReturn("first", "second");
        when(mapper.loadAll()).thenReturn(List.of(row(1, a, 1, 0)), List.of(row(1, b, 1, 0)));
        assertTrue(store.hasVectors(a));
        assertFalse(store.hasVectors(a));
        verify(mapper, times(2)).loadAll();
    }
}
