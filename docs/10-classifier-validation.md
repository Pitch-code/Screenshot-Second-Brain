# Classifier validation status

## Automated regression coverage

`SyntheticClassifierRegressionCorpus.kt` is a locked, authored OCR-text regression
corpus. Its structural test requires at least 200 distinct strings, broad category and
language coverage, and minimum counts for hard negatives, OCR corruption, ambiguity,
and abstention. It includes English, Hindi, Marathi, and Hinglish cases.

The selective-precision and coverage checks run only against those synthetic strings.
They detect decision drift and known failure shapes. They do **not** measure OCR,
image decoding, camera or app UI variation, device behavior, or production accuracy.
No percentage produced by that suite should be presented as real-world accuracy.

## Pending production gate

The production gate remains pending. It requires an explicitly consented corpus of at
least 200 real screenshot images and a device run through the actual image decoder,
OCR pipeline, and classifier. Stored or hand-authored text alone does not satisfy it.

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
