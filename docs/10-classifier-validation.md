# Classifier validation status

## Automated regression coverage

The repository contains two locked, authored regression suites:

- `SyntheticClassifierRegressionCorpus.kt` contains OCR-style text strings covering
  English, Hindi, Marathi, and Hinglish positives, hard negatives, corruption,
  ambiguity, and abstention.
- `SyntheticVisualRegressionCorpus.kt` contains ML Kit-style label names, indices,
  and confidences covering visual positives, generic-label hard negatives, and close
  category conflicts.

Both suites use synthetic test data. Their selective-precision and coverage checks
only detect decision drift in those authored tables. They do **not** measure ML Kit,
OCR, image decoding, camera or app UI variation, device behavior, or production
accuracy. No percentage produced by either suite should be presented as real-world
accuracy.

## Pending production gate

The production gate remains pending. It requires an explicitly consented corpus of at
least 200 real screenshot images and a device run through the actual image decoder,
OCR, image labeller, and classifiers. Stored or hand-authored text and label tuples do
not satisfy it.

Before that run:

1. Obtain informed consent for every source image and define retention and deletion.
2. Remove or mask names, account details, codes, addresses, and other personal data.
3. Include representative English, Hindi, Marathi, and Hinglish positives, hard
   negatives, ambiguous screens, OCR failures, and unrelated screenshots.
4. Keep labels separate from classifier output, then record the confusion and
   abstention results from the end-to-end device run.
5. Store only the minimum approved artefacts and do not add private screenshots to the
   repository by default.

Until this consented image run is complete, the project makes no production classifier
accuracy claim.
