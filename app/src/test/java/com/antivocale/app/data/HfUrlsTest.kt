package com.antivocale.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * The resolve-URL grammar for repo values that carry a subpath (the GigaAM
 * v4 layout, owner/name/dir): the subpath joins AFTER /resolve/main/. The
 * naive interpolation shipped v1.18.0 with 404 downloads for the whole v4
 * entry; these pins keep the grammar from regressing at every builder.
 */
class HfUrlsTest {

    @Test
    fun plainRepoKeepsTheCanonicalShape() {
        assertEquals(
            "https://huggingface.co/csukuangfj/parakeet/resolve/main/model.onnx",
            HfUrls.fileUrl("csukuangfj/parakeet", "model.onnx"),
        )
    }

    @Test
    fun subpathRepoPutsTheDirAfterResolveMain() {
        assertEquals(
            "https://huggingface.co/Altushkins/GigaAM-v4-onnx/resolve/main/" +
                "gigaam-v4-rnnt/encoder.int8.onnx",
            HfUrls.fileUrl(
                "Altushkins/GigaAM-v4-onnx/gigaam-v4-rnnt",
                "encoder.int8.onnx",
            ),
        )
    }

    @Test
    fun deepSubpathStaysIntactAfterTheBranchSegment() {
        assertEquals(
            "https://huggingface.co/owner/repo/resolve/main/a/b/file.bin",
            HfUrls.fileUrl("owner/repo/a/b", "file.bin"),
        )
    }

    @Test
    fun slashesAroundTheRepoAreToleratedNotDuplicated() {
        assertEquals(
            "https://huggingface.co/owner/repo/resolve/main/f.txt",
            HfUrls.fileUrl("/owner/repo/", "f.txt"),
        )
    }

    @Test
    fun malformedRepoFailsLoudly() {
        assertThrows(IllegalArgumentException::class.java) {
            HfUrls.fileUrl("justaname", "f.txt")
        }
    }

    @Test
    fun emptyInteriorSegmentsNormalizeInsteadOfBuildingBadPaths() {
        // The empty-segment filter collapses owner//name to the canonical
        // URL: no empty path segment can ever reach the resolve shape.
        assertEquals(
            "https://huggingface.co/owner/name/resolve/main/f.txt",
            HfUrls.fileUrl("owner//name", "f.txt"),
        )
    }

    // TASK-1179: the Models tab info sheet's browse links ride the same
    // grammar: a plain repo lands on the model-card page, a subpath repo on
    // its file tree, and a malformed repo id fails loudly like fileUrl.
    @Test
    fun browseUrlPlainRepoOpensTheModelCardPage() {
        assertEquals(
            "https://huggingface.co/Cactus-Compute/whistle",
            HfUrls.browseUrl("Cactus-Compute/whistle"),
        )
    }

    @Test
    fun browseUrlSubpathRepoOpensItsFileTree() {
        assertEquals(
            "https://huggingface.co/Altushkins/GigaAM-v4-onnx/tree/main/gigaam-v4-rnnt",
            HfUrls.browseUrl("Altushkins/GigaAM-v4-onnx/gigaam-v4-rnnt"),
        )
    }

    @Test
    fun browseUrlSingleSegmentFailsLikeFileUrl() {
        assertThrows(IllegalArgumentException::class.java) { HfUrls.browseUrl("just-a-name") }
    }

    @Test
    fun browseUrlSlashNoiseIsTrimmed() {
        assertEquals(
            "https://huggingface.co/owner/repo",
            HfUrls.browseUrl("/owner/repo/"),
        )
    }
}
