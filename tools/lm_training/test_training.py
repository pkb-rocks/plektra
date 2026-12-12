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
    def train(self, folder, *, pause=None, resume=False, corpus="fixed"):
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

    @patch("torch.cuda.is_available", return_value=False)
    @patch("torch.backends.mps.is_available", return_value=False)
    def test_cpu_fallback_requires_auto_or_explicit_cpu(self, *_):
        self.assertEqual(select_device("auto", "auto"), (torch.device("cpu"), torch.float32))
        for backend in ("rocm", "cuda", "mps"):
            with self.subTest(backend=backend), self.assertRaises(RuntimeError):
                select_device(backend, "auto")
