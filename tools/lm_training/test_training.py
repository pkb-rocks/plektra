"""Small, offline checks of resume state and backend selection."""
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest import TestCase
from unittest.mock import Mock, patch

import torch
from torch.utils.data import DataLoader
from training_device import select_device
from training_loop import fit
from transformers import LlamaConfig, LlamaForCausalLM


class TrainingTests(TestCase):
    def train(self, folder, *, pause=None, resume=False, corpus="fixed", precision=torch.float32):
        torch.manual_seed(19)
        # Five batches per epoch. Three optimizer steps cross an epoch boundary.
        data = torch.arange(80, dtype=torch.long).view(10, 8) % 17
        train = DataLoader(data, batch_size=2, shuffle=True, generator=torch.Generator().manual_seed(7))
        dev = DataLoader(data[:3], batch_size=2)
        model = LlamaForCausalLM(LlamaConfig(
            vocab_size=17, hidden_size=16, intermediate_size=32, num_hidden_layers=1,
            num_attention_heads=2, num_key_value_heads=1, max_position_embeddings=16,
        ))
        args = SimpleNamespace(lr=0.005, max_steps=6, eval_every=1, resume=resume, pause_at=pause)
        model.to(dtype=precision)
        root = Path(folder)
        fit(model, Mock(), train, dev, torch.device("cpu"), args, root, {"input": corpus},
            label="tiny", grad_accum=2, warmup=0.05, betas=(0.9, 0.95))
        return torch.load(root / "resume.pt", map_location="cpu", weights_only=True)

    def test_resume_mid_epoch_restores_best_model_optimizer_and_next_batch(self):
        with TemporaryDirectory() as baseline, TemporaryDirectory() as resumed:
            expected = self.train(baseline)
            partial = self.train(resumed, pause=3)
            self.assertEqual((partial["step"], partial["epoch_offset"]), (3, 1))
            with self.assertRaisesRegex(ValueError, "differ"):
                self.train(resumed, resume=True, corpus="different")
            with self.assertRaisesRegex(ValueError, "precision fp32"):
                self.train(resumed, resume=True, precision=torch.bfloat16)
            actual = self.train(resumed, resume=True)
            self.assertEqual([x["dev_ppl"] for x in expected["history"]],
                             [x["dev_ppl"] for x in actual["history"]])
            for key in ("best_model", "model"):
                for param, value in expected[key].items():
                    self.assertTrue(torch.equal(value, actual[key][param]), param)
            self.assertEqual(expected["scheduler"], actual["scheduler"])
            for index, state in expected["optimizer"]["state"].items():
                for param, value in state.items():
                    self.assertTrue(torch.equal(value, actual["optimizer"]["state"][index][param]), param)

    def test_exclude_all_next_word_answers(self):
        from train_refined_lm import load_external_blocklists, norm_key, word_4grams
        with TemporaryDirectory() as folder:
            cases = Path(folder) / "cases.jsonl"
            cases.write_text('{"context":"Thank you very","acceptable_targets":["much","kindly"]}', encoding="utf-8")
            _, norms, grams, _, _ = load_external_blocklists([cases])
            for completion in ("Thank you very much!", "Thank you very kindly"):
                self.assertIn(norm_key(completion), norms)
                self.assertTrue(word_4grams(completion) <= grams)
            cases.write_bytes(b"")
            with self.assertRaisesRegex(ValueError, "empty"):
                load_external_blocklists([cases])

    def test_reject_training_on_either_side_of_a_short_context_comparison(self):
        from train_refined_lm import load_external_blocklists, norm_key, word_4grams
        path = Path(__file__).with_name("plektra_public_regression_v2.jsonl")
        _, norms, grams, _, _ = load_external_blocklists([path])
        for context, words in (("Er hat ein", ["altes", "älteres", "alles"]),
                               ("Je prends un", ["café", "cafe", "cafés", "cape"])):
            for word in words:
                phrase = f"{context} {word}"
                self.assertIn(norm_key(phrase), norms)
                self.assertTrue(word_4grams(phrase + " Auto") & grams)

    def test_short_french_probes_are_filtered_inside_longer_sentences(self):
        from train_refined_lm import (
            load_external_blocklists,
            matches_excluded_phrase,
            sha256_file,
        )
        path = Path(__file__).with_name("plektra_public_regression_v2.jsonl")
        _, _, phrases, _, digests = load_external_blocklists([path])
        self.assertEqual(digests, [sha256_file(path)])
        for text in ("Cet été il pleut.", "Le petit garçon dort.", "Je voudrais être heureux.",
                     "Puis cet ete il pleut.", "Le petit garcon dort."):
            self.assertTrue(matches_excluded_phrase(text, phrases), text)
        self.assertFalse(matches_excluded_phrase("Cet incroyable voyage reste inoubliable.", phrases))

    def test_evaluation_distinguishes_legacy_and_matching_exclusions(self):
        from evaluate_lm import REG_PATH, sha256_file, verified_exclusions
        with TemporaryDirectory() as folder:
            cases = Path(folder) / "heldout.jsonl"
            cases.write_bytes(b"sample")
            self.assertFalse(verified_exclusions({"training": {"lang": "fr"}}, [cases]))
            meta = {"training": {"languages": ["fr", "en"],
                                 "exclusion_version": 2, "eval_exclusions": [sha256_file(p) for p in (cases, REG_PATH)]}}
            self.assertTrue(verified_exclusions(meta, [cases]))
            cases.write_bytes(b"changed")
            with self.assertRaisesRegex(ValueError, "exclusions"):
                verified_exclusions(meta, [cases])

    def test_trainer_and_modules_are_bound_to_the_training_revision(self):
        from package_model import source_reference, verified_training_source
        with patch("package_model.subprocess.check_output", return_value=b"source at training time"):
            source = source_reference("train_refined_lm.py", "a" * 40)
            training = {"source": source, "languages": ["fr", "en"]}
            self.assertEqual(source, verified_training_source(training))
            source["moduleSha256"]["training_loop.py"] = "0" * 64
            with self.assertRaisesRegex(ValueError, "revision"):
                verified_training_source(training)

    def test_wrong_corpus_language_rejected_before_sampling(self):
        import bz2

        from build_heldout import parse_eval_bucket_rows
        from train_multilang_lm import parse_tatoeba_tsv
        from train_refined_lm import parse_tatoeba_full
        with TemporaryDirectory() as folder:
            path = Path(folder) / "deu_sentences_detailed.tsv.bz2"
            path.write_bytes(bz2.compress(b"1\tfra\tParlez vous allemand ?\tauthor\n"))
            for read in (parse_tatoeba_tsv, parse_tatoeba_full):
                with self.assertRaisesRegex(ValueError, "language column"):
                    read(path, "de")
            with self.assertRaisesRegex(ValueError, "language column"):
                parse_eval_bucket_rows(path.parent, "deu", "de", set(), set())

    @patch("torch.cuda.is_available", return_value=False)
    @patch("torch.backends.mps.is_available", return_value=False)
    def test_cpu_fallback_requires_auto_or_explicit_cpu(self, *_):
        self.assertEqual(select_device("auto", "auto"), (torch.device("cpu"), torch.float32))
        for backend in ("rocm", "cuda", "mps"):
            with self.subTest(backend=backend), self.assertRaises(RuntimeError):
                select_device(backend, "auto")

    def test_parity_rejects_bad_earlier_logits_even_with_a_perfect_final_row(self):
        import numpy as np
        from sanitize_and_export_onnx import evaluate_parity
        ids = {"one": [1], "one word": [1, 2]}
        tokenizer = Mock()
        tokenizer.encode.side_effect = lambda text, **_: ids[text]
        model = Mock()
        logits = torch.tensor([[[9., 0., 0.], [0., 2., 0.]]])
        model.return_value.logits = logits
        with patch("sanitize_and_export_onnx.ort.InferenceSession") as session:
            result = logits.numpy().copy()
            session.return_value.run.side_effect = lambda _, inputs: [result[:, :inputs["input_ids"].shape[1]]]
            def check():
                return evaluate_parity(model, tokenizer, Path(__file__), ["one word"] * 12)
            metrics = {"pairs": 12, "multi_token_pairs": 10, "strong_reversals": 0, "margin_error_p95": 0.1}
            corrections = self.enterContext(patch("sanitize_and_export_onnx.correction_parity", return_value=metrics))
            self.assertTrue(check()["passed"])
            for bad in ({"pairs": 1}, {"multi_token_pairs": 0}, {"strong_reversals": 1}, {"margin_error_p95": 1.0}):
                corrections.return_value = metrics | bad
                self.assertFalse(check()["passed"])
            corrections.return_value = metrics
            result[0, 0] = [0., 0., 9.]
            measured = check()
            self.assertEqual(measured["top1_agreement"], 1.)
            self.assertFalse(measured["passed"])
            result[0, 0, 1] = np.nan
            with self.assertRaisesRegex(ValueError, "Non-finite"):
                check()

    def test_correction_margin_uses_every_position_and_distinct_pairs(self):
        import json

        import numpy as np
        from sanitize_and_export_onnx import correction_parity
        case = {"lang_profile": "de_en", "should_change": True, "id": "test",
                "context": "das", "gold": "Wort", "typed": "Wrot"}
        ids = {"das": [0], "das Wort": [0, 1, 2], "das Wrot": [0, 2, 1]}
        tokenizer = Mock()
        tokenizer.encode.side_effect = lambda text, **_: ids[text]
        model = Mock()
        logits = torch.tensor([[[0., 0., 0.], [0., 0., 4.], [0., 0., 0.]]])
        model.return_value.logits = logits
        session = Mock()
        session.run.return_value = [logits.numpy().copy()]
        with patch("sanitize_and_export_onnx.Path.read_text", return_value=(json.dumps(case) + "\n") * 12):
            def check():
                return correction_parity(model, tokenizer, session, ["de", "en"])
            self.assertEqual({"pairs": 1, "multi_token_pairs": 1, "strong_reversals": 0,
                              "margin_error_p95": 0.0}, check())
            session.run.return_value[0][0, 1] = np.array([0., 4., 0.])
            self.assertEqual(1, check()["strong_reversals"])
            self.assertAlmostEqual(8.0, check()["margin_error_p95"])

    def test_failed_parity_leaves_previous_export_untouched(self):
        from sanitize_and_export_onnx import export_clean_int8
        with TemporaryDirectory() as folder:
            output = Path(folder) / "model.onnx"
            output.write_bytes(b"previous")
            with patch("sanitize_and_export_onnx._export", return_value={"parity": {"passed": False}}):
                with self.assertRaisesRegex(ValueError, "parity failed"):
                    export_clean_int8(Path(folder), output, parity_prompts=["one word"])
            self.assertEqual(output.read_bytes(), b"previous")

    def test_packs_are_deterministic_and_do_not_replace_different_artifacts(self):
        from package_model import write_archive
        with TemporaryDirectory() as folder:
            a = Path(folder) / "a" / "test.zip"
            b = Path(folder) / "b" / "test.zip"
            write_archive(a, {"first": b"1", "second": b"2"})
            write_archive(b, {"second": b"2", "first": b"1"})
            self.assertEqual(a.read_bytes(), b.read_bytes())
            self.assertEqual(a.with_suffix(".zip.sha256").read_bytes(), b.with_suffix(".zip.sha256").read_bytes())
            with self.assertRaises(FileExistsError):
                write_archive(b, {"other": b"no"})
