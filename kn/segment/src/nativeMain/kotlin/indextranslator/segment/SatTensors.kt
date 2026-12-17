// [file offset, bytes] of each weight's raw data in the pinned sat-3l-sm `model.onnx` (sha256 1132546a...be99f,
// scripts/fetch_models.ts), in the slot order of libsat (src/sat-engine.zig). The same table as src/sat-tensors.ts,
// which the `sat-wasm` branch's tools/gen_tensors.py generates: a different model file means regenerating both.

package indextranslator.segment

internal const val SAT_MODEL_SIZE = 241_945_842L

/** Bytes before the first weight: the graph, which names every op and tensor. */
internal const val SAT_HEADER_BYTES = 343_532

/** FNV-1a (64 bits) of those bytes. */
internal const val SAT_HEADER_HASH = 0x6b4636f797ef75f4L

internal class SatTensor(val offset: Long, val bytes: Long)

internal val SAT_TENSORS: List<SatTensor> = listOf(
    SatTensor(25_943_891, 192_001_536), // roberta.embeddings.word_embeddings.weight_Q8 [250002, 768]
    SatTensor(217_945_495, 24_000_192), // roberta.embeddings.word_embeddings.weight_scales [250002, 24]
    SatTensor(343_532, 1_579_008), // roberta.embeddings.position_embeddings.weight [514, 768]
    SatTensor(1_922_602, 3_072), // roberta.embeddings.token_type_embeddings.weight [1, 768]
    SatTensor(1_925_722, 3_072), // roberta.embeddings.LayerNorm.weight [768]
    SatTensor(1_928_840, 3_072), // roberta.embeddings.LayerNorm.bias [768]
    SatTensor(2_053_641, 589_824), // onnx::MatMul_429_Q8 [768, 24, 32]
    SatTensor(2_643_505, 73_728), // onnx::MatMul_429_scales [768, 24]
    SatTensor(2_717_271, 589_824), // onnx::MatMul_430_Q8 [768, 24, 32]
    SatTensor(3_307_135, 73_728), // onnx::MatMul_430_scales [768, 24]
    SatTensor(3_380_901, 589_824), // onnx::MatMul_433_Q8 [768, 24, 32]
    SatTensor(3_970_765, 73_728), // onnx::MatMul_433_scales [768, 24]
    SatTensor(4_044_531, 589_824), // onnx::MatMul_439_Q8 [768, 24, 32]
    SatTensor(4_634_395, 73_728), // onnx::MatMul_439_scales [768, 24]
    SatTensor(4_708_163, 2_359_296), // onnx::MatMul_440_Q8 [3072, 24, 32]
    SatTensor(7_067_499, 294_912), // onnx::MatMul_440_scales [3072, 24]
    SatTensor(7_362_451, 2_359_296), // onnx::MatMul_441_Q8 [768, 96, 32]
    SatTensor(9_721_787, 294_912), // onnx::MatMul_441_scales [768, 96]
    SatTensor(1_931_974, 3_072), // roberta.encoder.layer.0.attention.self.query.bias [768]
    SatTensor(1_935_106, 3_072), // roberta.encoder.layer.0.attention.self.key.bias [768]
    SatTensor(1_938_240, 3_072), // roberta.encoder.layer.0.attention.self.value.bias [768]
    SatTensor(1_941_376, 3_072), // roberta.encoder.layer.0.attention.output.dense.bias [768]
    SatTensor(1_944_518, 3_072), // roberta.encoder.layer.0.attention.output.LayerNorm.weight [768]
    SatTensor(1_947_658, 3_072), // roberta.encoder.layer.0.attention.output.LayerNorm.bias [768]
    SatTensor(1_950_790, 12_288), // roberta.encoder.layer.0.intermediate.dense.bias [3072]
    SatTensor(1_963_132, 3_072), // roberta.encoder.layer.0.output.dense.bias [768]
    SatTensor(1_966_264, 3_072), // roberta.encoder.layer.0.output.LayerNorm.weight [768]
    SatTensor(1_969_394, 3_072), // roberta.encoder.layer.0.output.LayerNorm.bias [768]
    SatTensor(10_016_737, 589_824), // onnx::MatMul_442_Q8 [768, 24, 32]
    SatTensor(10_606_601, 73_728), // onnx::MatMul_442_scales [768, 24]
    SatTensor(10_680_367, 589_824), // onnx::MatMul_443_Q8 [768, 24, 32]
    SatTensor(11_270_231, 73_728), // onnx::MatMul_443_scales [768, 24]
    SatTensor(11_343_997, 589_824), // onnx::MatMul_446_Q8 [768, 24, 32]
    SatTensor(11_933_861, 73_728), // onnx::MatMul_446_scales [768, 24]
    SatTensor(12_007_627, 589_824), // onnx::MatMul_452_Q8 [768, 24, 32]
    SatTensor(12_597_491, 73_728), // onnx::MatMul_452_scales [768, 24]
    SatTensor(12_671_259, 2_359_296), // onnx::MatMul_453_Q8 [3072, 24, 32]
    SatTensor(15_030_595, 294_912), // onnx::MatMul_453_scales [3072, 24]
    SatTensor(15_325_547, 2_359_296), // onnx::MatMul_454_Q8 [768, 96, 32]
    SatTensor(17_684_883, 294_912), // onnx::MatMul_454_scales [768, 96]
    SatTensor(1_972_528, 3_072), // roberta.encoder.layer.1.attention.self.query.bias [768]
    SatTensor(1_975_660, 3_072), // roberta.encoder.layer.1.attention.self.key.bias [768]
    SatTensor(1_978_794, 3_072), // roberta.encoder.layer.1.attention.self.value.bias [768]
    SatTensor(1_981_930, 3_072), // roberta.encoder.layer.1.attention.output.dense.bias [768]
    SatTensor(1_985_072, 3_072), // roberta.encoder.layer.1.attention.output.LayerNorm.weight [768]
    SatTensor(1_988_212, 3_072), // roberta.encoder.layer.1.attention.output.LayerNorm.bias [768]
    SatTensor(1_991_344, 12_288), // roberta.encoder.layer.1.intermediate.dense.bias [3072]
    SatTensor(2_003_686, 3_072), // roberta.encoder.layer.1.output.dense.bias [768]
    SatTensor(2_006_818, 3_072), // roberta.encoder.layer.1.output.LayerNorm.weight [768]
    SatTensor(2_009_948, 3_072), // roberta.encoder.layer.1.output.LayerNorm.bias [768]
    SatTensor(17_979_833, 589_824), // onnx::MatMul_455_Q8 [768, 24, 32]
    SatTensor(18_569_697, 73_728), // onnx::MatMul_455_scales [768, 24]
    SatTensor(18_643_463, 589_824), // onnx::MatMul_456_Q8 [768, 24, 32]
    SatTensor(19_233_327, 73_728), // onnx::MatMul_456_scales [768, 24]
    SatTensor(19_307_093, 589_824), // onnx::MatMul_459_Q8 [768, 24, 32]
    SatTensor(19_896_957, 73_728), // onnx::MatMul_459_scales [768, 24]
    SatTensor(19_970_723, 589_824), // onnx::MatMul_465_Q8 [768, 24, 32]
    SatTensor(20_560_587, 73_728), // onnx::MatMul_465_scales [768, 24]
    SatTensor(20_634_355, 2_359_296), // onnx::MatMul_466_Q8 [3072, 24, 32]
    SatTensor(22_993_691, 294_912), // onnx::MatMul_466_scales [3072, 24]
    SatTensor(23_288_643, 2_359_296), // onnx::MatMul_467_Q8 [768, 96, 32]
    SatTensor(25_647_979, 294_912), // onnx::MatMul_467_scales [768, 96]
    SatTensor(2_013_082, 3_072), // roberta.encoder.layer.2.attention.self.query.bias [768]
    SatTensor(2_016_214, 3_072), // roberta.encoder.layer.2.attention.self.key.bias [768]
    SatTensor(2_019_348, 3_072), // roberta.encoder.layer.2.attention.self.value.bias [768]
    SatTensor(2_022_484, 3_072), // roberta.encoder.layer.2.attention.output.dense.bias [768]
    SatTensor(2_025_626, 3_072), // roberta.encoder.layer.2.attention.output.LayerNorm.weight [768]
    SatTensor(2_028_766, 3_072), // roberta.encoder.layer.2.attention.output.LayerNorm.bias [768]
    SatTensor(2_031_898, 12_288), // roberta.encoder.layer.2.intermediate.dense.bias [3072]
    SatTensor(2_044_240, 3_072), // roberta.encoder.layer.2.output.dense.bias [768]
    SatTensor(2_047_372, 3_072), // roberta.encoder.layer.2.output.LayerNorm.weight [768]
    SatTensor(2_050_502, 3_072), // roberta.encoder.layer.2.output.LayerNorm.bias [768]
    SatTensor(25_942_926, 768), // onnx::MatMul_468_Q8 [1, 24, 32]
    SatTensor(25_943_730, 96), // onnx::MatMul_468_scales [1, 24]
    SatTensor(2_053_599, 4), // classifier.bias [1]
)
