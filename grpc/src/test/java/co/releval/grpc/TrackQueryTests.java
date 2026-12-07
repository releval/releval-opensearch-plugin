/* SPDX-License-Identifier: Apache-2.0 */
package co.releval.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.Value;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class TrackQueryTests {
    @Test
    void buildsEveryField() {
        var timestamp = Instant.parse("2026-12-07T01:02:03.123456789Z");
        var request = TrackQuery.builder("café ☕")
                .queryId("q1")
                .queryResponseId("r1")
                .application("catalog")
                .clientId("browser")
                .objectIdField("sku")
                .timestamp(timestamp)
                .queryAttributes(Map.of("cohort", "blue"))
                .hitIds(List.of("sku-2", "sku-1", "sku-2"))
                .build()
                .request();

        assertThat(request.getUserQuery()).isEqualTo("café ☕");
        assertThat(request.getQueryId()).isEqualTo("q1");
        assertThat(request.getQueryResponseId()).isEqualTo("r1");
        assertThat(request.getApplication()).isEqualTo("catalog");
        assertThat(request.getClientId()).isEqualTo("browser");
        assertThat(request.getObjectIdField()).isEqualTo("sku");
        var sent = request.getTimestamp();
        assertThat(Instant.ofEpochSecond(sent.getSeconds(), sent.getNanos())).isEqualTo(timestamp);
        assertThat(request.getQueryAttributesOrThrow("cohort").getStringValue()).isEqualTo("blue");
        assertThat(request.getQueryResponseHitIdsList()).containsExactly("sku-2", "sku-1", "sku-2");
    }

    @Test
    void leavesUnsetAndNullFieldsAbsent() {
        var request = TrackQuery.builder("q")
                .queryId(null)
                .application(null)
                .timestamp(null)
                .build()
                .request();

        assertThat(request.getUserQuery()).isEqualTo("q");
        assertThat(request.hasQueryId()).isFalse();
        assertThat(request.hasQueryResponseId()).isFalse();
        assertThat(request.hasApplication()).isFalse();
        assertThat(request.hasClientId()).isFalse();
        assertThat(request.hasObjectIdField()).isFalse();
        assertThat(request.hasTimestamp()).isFalse();
        assertThat(request.getQueryAttributesMap()).isEmpty();
        assertThat(request.getQueryResponseHitIdsList()).isEmpty();
    }

    @Test
    void convertsJsonAttributesToProtobufValues() {
        var experiment = new LinkedHashMap<String, Object>();
        experiment.put("active", true);
        experiment.put("missing", null);
        experiment.put("values", Arrays.asList(null, 2.5, "雪", List.of(1)));

        var request = TrackQuery.builder("q")
                .queryAttributes(Map.of(
                        "experiment",
                        experiment,
                        "numbers",
                        List.of(2, 3L, BigInteger.TEN, new BigDecimal("0.5"), 1.5f)))
                .build()
                .request();

        var struct = request.getQueryAttributesOrThrow("experiment").getStructValue();
        assertThat(struct.getFieldsOrThrow("active").getBoolValue()).isTrue();
        assertThat(struct.getFieldsOrThrow("missing").hasNullValue()).isTrue();
        var values = struct.getFieldsOrThrow("values").getListValue().getValuesList();
        assertThat(values.get(0).hasNullValue()).isTrue();
        assertThat(values.get(1).getNumberValue()).isEqualTo(2.5);
        assertThat(values.get(2).getStringValue()).isEqualTo("雪");
        assertThat(values.get(3).getListValue().getValues(0).getNumberValue()).isEqualTo(1);
        assertThat(request.getQueryAttributesOrThrow("numbers").getListValue().getValuesList())
                .extracting(Value::getNumberValue)
                .containsExactly(2.0, 3.0, 10.0, 0.5, 1.5);
    }

    @Test
    void rejectsAttributesThatJsonCannotRepresent() {
        var builder = TrackQuery.builder("q");

        assertThatThrownBy(() -> builder.queryAttributes(Map.of("when", Instant.EPOCH)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(Instant.class.getName());
    }

    @Test
    void reportsTheEncodedSize() {
        var query = TrackQuery.builder("winter coat").hitIds(List.of("a", "b")).build();

        assertThat(query.serializedSize()).isEqualTo(query.request().toByteArray().length);
    }
}
