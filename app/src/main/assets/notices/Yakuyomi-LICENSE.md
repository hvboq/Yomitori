# Yakuyomi — 授權說明 / License notice

本 repo 是 [mihon](https://github.com/mihonapp/mihon)（Apache-2.0）的 fork，加上 Yakuyomi 自己的程式碼（翻譯與夜讀的整合層，以及閱讀器、書庫、瀏覽、擷取等 fork 功能），並以 git submodule 內含 **Yakuyomi 引擎**（GPL-3.0；翻譯部分移植自 [manga-image-translator](https://github.com/zyddnys/manga-image-translator)），引擎裡再以 submodule 內含 **[yakuyomi-nightread](https://github.com/joyeli/yakuyomi-nightread) 夜讀函式庫**（GPL-3.0）。

- **mihon 原始碼**：Apache-2.0 — 保留原 [`LICENSE`](LICENSE) 與其著作權 / attribution。
- **Yakuyomi 自己的程式碼 + 內含的引擎與夜讀函式庫 + 組合後的 app 整體**：**GPL-3.0**（因含 GPL-3.0 引擎；Apache-2.0 與 GPL-3.0 相容 → 組合作品為 GPL-3.0）。
- **翻譯模型權重（Apache-2.0 / MIT，經 `yomitori-engine` 的 `models-v6` release 散布；亦可 BYOM 手動放或自來源取得）**：
  - **S1 版面分析（`koharu_rfdetr_648`）**：Apache-2.0 — 源自 Hugging Face [mayocream/koharu-layout-highres](https://huggingface.co/mayocream/koharu-layout-highres)（我方兩階段合併為單一 NCNN 圖）。
  - **S2 / S3 漫畫偵測與辨識（`manga_det_v03`、`manga_rec_v03`、`manga_ngram_v03`）**：Apache-2.0 — 源自 Hugging Face [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga)（我方 NCNN 轉換與視覺門控 3-gram 字元語言模型）。
  - **S6 自適應去字遮罩（`mask_unet_s6`）**：MIT — 移植與轉換自 [qwopqwop200/Aidoku](https://github.com/qwopqwop200/Aidoku)。
  - **S7 整頁去字修復（`aot_1024`）**：MIT — 源自 Hugging Face [mayocream/aot-inpainting](https://huggingface.co/mayocream/aot-inpainting)（我方 NCNN 轉換）。
  - （註：v1–v5 舊版曾使用源自 [manga-image-translator](https://github.com/zyddnys/manga-image-translator) 之 GPL-3.0 模型；`models-v6` 已全數替換為上述 Aidoku V2 相容權重。）
- **夜讀用人物分割模型權重（非 GPL-3.0；選配、預設關）**：兩顆皆非 manga-image-translator 的，裝置端檔是我方 NCNN 轉檔；透過 engine repo 的 `models-v5` release 散布，**僅供研究／非商業用途**、附下列出處歸屬，權利人提出要求即下架；使用者亦可自行從出處取得權重（BYOM）。
  - **YOLO11-seg**（`manga_seg_s`）：權重來自 Hugging Face [anonimkaq4/manga-page-element-segmentation](https://huggingface.co/anonimkaq4/manga-page-element-segmentation)（模型卡 `license: other`；[Ultralytics](https://github.com/ultralytics/ultralytics) YOLO11 為 AGPL-3.0）。以 MangaSeg／Manga109-s 標註訓練；模型卡要求再散布或商用前自行確認 MangaSeg、Manga109-s 與 Ultralytics 的授權、標註「Copyrighted by Minshan Xie」、並引用 MangaSeg 論文（CVPR 2025）。
  - **CartoonSegmentation**（`cartoonseg`，RTMDet-Ins）：權重來自 Hugging Face [Jakaline/CartoonSegmentationOnnx](https://huggingface.co/Jakaline/CartoonSegmentationOnnx)；上游 [CartoonSegmentation/CartoonSegmentation](https://github.com/CartoonSegmentation/CartoonSegmentation) 無 LICENSE 檔、README 亦未寫授權；原始 PyTorch 權重的 Hugging Face 模型卡（[dreMaz/AnimeInstanceSegmentation](https://huggingface.co/dreMaz/AnimeInstanceSegmentation)）寫 MIT，我們轉檔所用的 ONNX 版沒有模型卡；訓練資料含 Manga109。
- **字型**：未 bundle（系統 CJK fallback）。

散布時：請把本說明、mihon 的 `LICENSE`（Apache-2.0）、引擎的 `LICENSE`（GPL-3.0）與夜讀函式庫的 `LICENSE`（GPL-3.0，`yakuyomi-engine/yakuyomi-nightread/LICENSE`）一併保留。

---

This repository is a fork of [mihon](https://github.com/mihonapp/mihon) (Apache-2.0) plus Yakuyomi's own code (the translation and night-reading integration layer, and fork features such as the reader, library, browse and capture additions), bundling the **Yakuyomi engine** (GPL-3.0; its translation part is ported from manga-image-translator) as a git submodule, which in turn bundles the **[yakuyomi-nightread](https://github.com/joyeli/yakuyomi-nightread) night-reading library** (GPL-3.0) as its own submodule.

- **mihon's original code**: Apache-2.0 — its [`LICENSE`](LICENSE) and attribution are preserved.
- **Yakuyomi's own code + the bundled engine and night-reading library + the combined app as a whole**: **GPL-3.0** (it includes the GPL-3.0 engine; Apache-2.0 is GPL-3.0-compatible, so the combined work is GPL-3.0).
- **Translation model weights (Apache-2.0 / MIT; distributed via `yomitori-engine` `models-v6` release, or bring your own)**:
  - **S1 Layout detection (`koharu_rfdetr_648`)**: Apache-2.0 — from Hugging Face [mayocream/koharu-layout-highres](https://huggingface.co/mayocream/koharu-layout-highres) (our merged single-Net NCNN conversion).
  - **S2 / S3 Manga text detection & recognition (`manga_det_v03`, `manga_rec_v03`, `manga_ngram_v03`)**: Apache-2.0 — from Hugging Face [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga) (our NCNN conversions and visually-gated 3-gram character LM).
  - **S6 Text-removal mask (`mask_unet_s6`)**: MIT — ported and converted from [qwopqwop200/Aidoku](https://github.com/qwopqwop200/Aidoku).
  - **S7 Inpainting (`aot_1024`)**: MIT — from Hugging Face [mayocream/aot-inpainting](https://huggingface.co/mayocream/aot-inpainting) (our NCNN conversion).
  - (Legacy v1–v5 releases previously distributed GPL-3.0 weights converted from [manga-image-translator](https://github.com/zyddnys/manga-image-translator), replaced by the 5-model `models-v6` set above.)
- **Character-segmentation weights for night reading** (not GPL-3.0; optional, off by default): neither comes from manga-image-translator; the on-device files are our NCNN conversions, redistributed from the engine repo's `models-v5` release **for research / non-commercial use only**, with the attribution below, and taken down on a rights holder's request. You can also obtain the weights from the sources yourself (bring your own model).
  - **YOLO11-seg** (`manga_seg_s`): weights from Hugging Face [anonimkaq4/manga-page-element-segmentation](https://huggingface.co/anonimkaq4/manga-page-element-segmentation) (model card `license: other`; [Ultralytics](https://github.com/ultralytics/ultralytics) YOLO11 is AGPL-3.0). Trained on MangaSeg / Manga109-s annotations; the model card asks anyone redistributing or using it commercially to verify the MangaSeg, Manga109-s and Ultralytics licenses themselves, to credit it as "Copyrighted by Minshan Xie", and to cite the MangaSeg paper (CVPR 2025).
  - **CartoonSegmentation** (`cartoonseg`, RTMDet-Ins): weights from Hugging Face [Jakaline/CartoonSegmentationOnnx](https://huggingface.co/Jakaline/CartoonSegmentationOnnx); the upstream [CartoonSegmentation/CartoonSegmentation](https://github.com/CartoonSegmentation/CartoonSegmentation) repository has no LICENSE file and its README states no license; the Hugging Face model card of the original PyTorch weights ([dreMaz/AnimeInstanceSegmentation](https://huggingface.co/dreMaz/AnimeInstanceSegmentation)) says MIT, while the ONNX version we converted from has no model card; training data includes Manga109.
- **Fonts** are not bundled (system CJK fallback).

When distributing: keep this notice, mihon's `LICENSE` (Apache-2.0), the engine's `LICENSE` (GPL-3.0) and the night-reading library's `LICENSE` (GPL-3.0, `yakuyomi-engine/yakuyomi-nightread/LICENSE`) together.
