package com.sona.api.document.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class PdfTableLayoutUnitTest {
    @Test
    void headerOnlyTableProducesOneTitleLineAndNoCarry() {
        var layout = PdfTables.layout(List.of(cell(0, 0, 50, 16, "Benefit"), cell(50, 0, 100, 16, "Amount")), null);

        assertThat(layout.lines()).containsExactly("■ Benefit | Amount");
        assertThat(layout.carry()).isNull();
    }

    @Test
    void irregularTableWithoutHeadersPreservesRowsAndCellOrder() {
        var layout = PdfTables.layout(
                List.of(cell(52, 0, 100, 18, "250"), cell(0, 0, 52, 18, "Oct 1"), cell(0, 18, 100, 36, "Unsplit row")),
                null);

        assertThat(layout.lines()).containsExactly("■ Oct 1 | 250", "■ Unsplit row");
        assertThat(layout.carry().header()).isEmpty();
    }

    @Test
    void unmatchedCellsArePreservedEvenWhenTheySpanSeveralLabeledRows() {
        var layout = PdfTables.layout(
                List.of(
                        cell(0, 0, 50, 18, "Benefit"),
                        cell(50, 0, 100, 18, "Amount"),
                        cell(0, 18, 50, 36, "Surgery"),
                        cell(0, 36, 50, 54, "Hospitalization"),
                        cell(50, 18, 100, 54, "250 per claim")),
                null);

        assertThat(layout.lines())
                .containsExactly("■ Benefit: Surgery", "■ Benefit: Hospitalization", "  250 per claim");
        assertThat(layout.carry().lastRowLabel()).isEqualTo("Hospitalization");
    }

    private static PdfTables.Cell cell(double left, double top, double right, double bottom, String text) {
        return new PdfTables.Cell(new PdfTables.Box(left, top, right, bottom), text);
    }
}
