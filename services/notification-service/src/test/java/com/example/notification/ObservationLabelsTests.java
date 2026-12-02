package com.example.notification;
import com.example.notification.observation.application.ObservationLabels;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
class ObservationLabelsTests {
    @Test void arbitraryInputNeverBecomesALabel(){assertThat(ObservationLabels.cause("customer-123-secret-error")).isEqualTo("UNKNOWN");assertThat(ObservationLabels.cause(null)).isEqualTo("NONE");assertThat(ObservationLabels.cause("RECEIVER_IO")).isEqualTo("RECEIVER");}
}
