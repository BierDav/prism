"""openWakeWord's melspectrogram and embedding models in PyTorch, batched on MPS, computing exactly what
the phone's streaming (80 ms steps, WakeModel.kt) computes for a clip's last 16 windows."""
import numpy as np, torch, onnx, onnx.numpy_helper

import openwakeword, os
M = os.path.join(os.path.dirname(openwakeword.__file__), "resources", "models") + "/"
DEV = "mps" if torch.backends.mps.is_available() else "cpu"


class Feats:
    def __init__(self, dev=DEV):
        self.dev = dev
        m = onnx.load(M + "melspectrogram.onnx")
        w = {i.name: torch.from_numpy(onnx.numpy_helper.to_array(i).copy()) for i in m.graph.initializer}
        self.re, self.im = w["0.stft.conv_real.weight"].to(dev), w["0.stft.conv_imag.weight"].to(dev)
        self.melW = w["1.melW"].to(dev)
        self.emb = FullEmb().eval().to(dev)

    @torch.no_grad()
    def __call__(self, x_int16, frames=16):
        """(B, samples) int16 -> (B, frames, 96): the last `frames` embeddings, as embed_clips gives them."""
        x = torch.from_numpy(x_int16.astype(np.float32)).to(self.dev)
        x = x[:, None, :]
        re = torch.nn.functional.conv1d(x, self.re, stride=160)  # (B, 257, T)
        im = torch.nn.functional.conv1d(x, self.im, stride=160)
        mel = (re ** 2 + im ** 2).transpose(1, 2) @ self.melW  # (B, T, 32)
        db = 10 * torch.log10(mel.clamp(min=1e-10))
        B, T, _ = db.shape
        # As streamed (80 ms steps, the clip ending with one): a step's 8 frames are k = 8i-3 .. 8i+4,
        # and the model clips each step's frames at 80 dB under that step's loudest.
        assert (T + 3) % 8 == 0, T
        padded = torch.nn.functional.pad(db, (0, 0, 3, 0), value=-1e9)  # frames -3..-1
        steps = padded.reshape(B, (T + 3) // 8, 8, 32)
        floor = steps.amax(dim=(2, 3), keepdim=True) - 80
        db = torch.maximum(steps, floor).reshape(B, T + 3, 32)[:, 3:]
        spec = db / 10 + 2
        # Windows end where a step ends (frame 8i+4): drop frame 0 so the windows start at 1 + 8t.
        return self.emb(spec[:, 1:])[:, -frames:].float().cpu().numpy()


class FullEmb(torch.nn.Module):
    """The embedding model run over a whole spectrogram at once: its time convolutions are
    unpadded and its pooling strides 8 frames in all, so output t is the window from frame 8t."""

    def __init__(self):
        super().__init__()
        m = onnx.load(M + "embedding_model.onnx")
        init = {i.name: torch.from_numpy(onnx.numpy_helper.to_array(i).copy()) for i in m.graph.initializer}
        self.ops = []
        for n in m.graph.node:
            a = {x.name: onnx.helper.get_attribute_value(x) for x in n.attribute}
            if n.op_type == "Conv":
                w = init[n.input[1]]
                b = init[n.input[2]] if len(n.input) > 2 else None
                pads = a.get("pads", [0, 0, 0, 0])
                self.ops.append(("conv", w, b, (pads[0], pads[1])))
            elif n.op_type == "LeakyRelu":
                self.ops.append(("leaky", a["alpha"]))
            elif n.op_type == "Max":
                self.ops.append(("max", init[n.input[1]].reshape(())))
            elif n.op_type == "MaxPool":
                self.ops.append(("pool", tuple(a["kernel_shape"]), tuple(a["strides"])))
        for i, op in enumerate(self.ops):
            for j, t in enumerate(op):
                if isinstance(t, torch.Tensor):
                    self.register_buffer(f"t{i}_{j}", t)

    def forward(self, spec):  # (B, T, 32) -> (B, (T-76)//8+1, 96)
        x = spec[:, None]
        for i, op in enumerate(self.ops):
            if op[0] == "conv":
                w = getattr(self, f"t{i}_1"); b = getattr(self, f"t{i}_2", None)
                x = torch.nn.functional.conv2d(x, w, b, padding=op[3])
            elif op[0] == "leaky":
                x = torch.nn.functional.leaky_relu(x, op[1])
            elif op[0] == "max":
                x = torch.clamp(x, min=float(getattr(self, f"t{i}_1")))
            else:
                x = torch.nn.functional.max_pool2d(x, op[1], op[2])
        return x[:, :, :, 0].transpose(1, 2)
