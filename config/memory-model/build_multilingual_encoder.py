#!/usr/bin/env python3
"""Build the bundled memory-search model from Google's published SavedModel.

The app ships Universal Sentence Encoder Multilingual, version 3, as
`app/src/main/assets/multilingual_sentence_encoder.task`. Google publishes it as
a TensorFlow SavedModel that tokenizes inside the graph, with operations the
app's runtime (MediaPipe Text Embedder on LiteRT) does not have. This script is
how the shipped file is made from the published one, so it can be made again.

Upstream (Apache License 2.0):
  https://www.kaggle.com/models/google/universal-sentence-encoder/tensorFlow2/multilingual/2
  The downloaded archive has the SHA-256 in UPSTREAM_SHA256 below.

What changes on the way:
  - The variables are frozen into the graph.
  - The SentencePiece tokenizer leaves the graph and goes beside it: MediaPipe
    tokenizes the text itself and hands over the ids, padded with -1.
  - The embedding lookup split over 17 shards becomes one table read by one
    Gather. The rows are the same.
  - The weights are quantized to 8 bits (dynamic range), 278 MB -> 72 MB.
  - The output shape is written down as [1, 512]. MediaPipe 1.5 refuses a model
    whose output shape is open.
  - The input holds up to 2048 ids. MediaPipe refuses a longer text, and the
    size of the file does not depend on the number.
Nothing is trained or tuned.

Made with Python 3.13, tensorflow 2.21.0, tensorflow-text 2.21.1, numpy 2.5.4 and
sentencepiece 0.2.3; another version may write a different file.

Usage:
  python3 config/memory-model/build_multilingual_encoder.py --archive <the .tar.gz> \\
      [--out app/src/main/assets/multilingual_sentence_encoder.task]

The script compares the result with the published model on a few sentences and
prints the SHA-256 of what it wrote. The same versions give the same bytes, those
in MODEL_SHA256. After a change here, record the memory fixtures again
(`app/src/test/resources/memory/record_supersede_vectors.py`).
"""

import argparse
import hashlib
import os
import sys
import tarfile
import tempfile
import zipfile

import numpy as np
import sentencepiece
import tensorflow as tf
import tensorflow_text  # noqa: F401  registers the SentencePiece operations of the SavedModel
from tensorflow.lite.tools import flatbuffer_utils
from tensorflow.python.framework import tensor_util
from tensorflow.python.framework.convert_to_constants import convert_variables_to_constants_v2

UPSTREAM_SHA256 = "9be2b5cd304d057f32085dd94d4d5b861983eaf80f4dc912ec930a1078795215"
MODEL_SHA256 = "9260c0f244184d89d5c2842ba6bd49077c6e108224d779a29ca133b66cd8d0a0"

ROOT = os.path.normpath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".."))
DEFAULT_OUT = os.path.join(ROOT, "app", "src", "main", "assets", "multilingual_sentence_encoder.task")

MAX_IDS = 2048
DIMENSION = 512
SHARDS = 17

# Node names inside the published graph.
PREFIX = "StatefulPartitionedCall/"
SPARSE_IDS = PREFIX + "text_preprocessor/RaggedToSparse/RaggedTensorToSparse"
LOOKUP = PREFIX + "EncoderDNN/EmbeddingLookup/EmbeddingLookupUnique/"
TOKEN_EMBEDDINGS = LOOKUP + "Reshape_1"

# The names MediaPipe's Text Embedder looks for in a model bundle.
BUNDLE_MODEL = "gecko.tflite"
BUNDLE_TOKENIZER = "sentencepiece.model"
# A zip stores a time per entry. A fixed one keeps the file the same from run to run.
BUNDLE_TIME = (1980, 1, 1, 0, 0, 0)

SAMPLES = [
    "Lives in Berlin",
    "Has a dentist appointment on Monday at nine",
    "The user's daughter is allergic to penicillin.",
    "Живёт в Берлине",
    "У дочери аллергия на пенициллин.",
    "Vive en Berlín",
    "La hija es alérgica a la penicilina.",
    "dog",
    "The cat sleeps on the warm windowsill all day. " * 40,
]
# 8-bit weights move a vector a little: over 111 facts and questions in three
# languages the smallest cosine to the published model was 0.9765. Far below that,
# the conversion went wrong.
MIN_COSINE = 0.97


def sha256(path):
    digest = hashlib.sha256()
    with open(path, "rb") as stream:
        for block in iter(lambda: stream.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def freeze(saved_model_dir):
    """The serving graph with its variables as constants."""
    model = tf.saved_model.load(saved_model_dir)
    function = model.signatures["serving_default"]
    # Without the inlining the variables stay inside functions, as resources.
    frozen = convert_variables_to_constants_v2(function, aggressive_inlining=True)
    return model, frozen.graph.as_graph_def()


def tokenizer_model(graph_def):
    """The SentencePiece model the published graph carries as an attribute of its tokenizer."""
    nodes = list(graph_def.node) + [node for function in graph_def.library.function for node in function.node_def]
    models = {node.attr["model"].s for node in nodes if node.op == "SentencepieceOp"}
    if len(models) != 1:
        sys.exit("expected one SentencePiece model in the graph, found %d" % len(models))
    return models.pop()


def constant(nodes, name):
    node = nodes[name.lstrip("^").split(":")[0]]
    while node.op == "Identity":
        node = nodes[node.input[0].split(":")[0]]
    return tensor_util.MakeNdarray(node.attr["value"].tensor)


def embedding_table(nodes):
    """One table out of the shards: the graph keeps id n in shard n % 17, row n // 17."""
    gathers = [LOOKUP + "embedding_lookup/Gather" + ("_%d" % shard if shard else "") for shard in range(SHARDS)]
    shards = [constant(nodes, nodes[name].input[0]) for name in gathers]
    return np.stack(shards, axis=1).reshape(-1, DIMENSION)


def without_tokenizer(graph_def):
    """The graph from the token ids on; tokenizer and sharded lookup become placeholders."""
    replaced = {
        SPARSE_IDS: "indices",
        SPARSE_IDS + ":0": "indices",
        SPARSE_IDS + ":1": "values",
        SPARSE_IDS + ":2": "shape",
        TOKEN_EMBEDDINGS: "embeddings",
        TOKEN_EMBEDDINGS + ":0": "embeddings",
    }
    rewired = tf.compat.v1.GraphDef()
    rewired.versions.CopyFrom(graph_def.versions)
    for node in graph_def.node:
        if node.name in (SPARSE_IDS, TOKEN_EMBEDDINGS):
            continue
        copy = rewired.node.add()
        copy.CopyFrom(node)
        del copy.input[:]
        copy.input.extend(replaced.get(name, name) for name in node.input)
    for name, dtype, shape in (
        ("indices", tf.int64, [None, 2]),
        ("values", tf.int32, [None]),
        ("shape", tf.int64, [2]),
        ("embeddings", tf.float32, [None, DIMENSION]),
    ):
        placeholder = rewired.node.add()
        placeholder.name = name
        placeholder.op = "Placeholder"
        placeholder.attr["dtype"].type = dtype.as_datatype_enum
        placeholder.attr["shape"].shape.CopyFrom(tf.TensorShape(shape).as_proto())
    return tf.compat.v1.graph_util.extract_sub_graph(rewired, ["Identity"])


def convert(graph_def, table):
    """The 8-bit LiteRT model: ids [1, MAX_IDS] padded with -1 in, a vector [1, DIMENSION] out."""
    graph = without_tokenizer(graph_def)
    placeholders = {node.name for node in graph.node if node.op == "Placeholder"}
    rows = tf.constant(table)

    @tf.function(input_signature=[tf.TensorSpec([1, MAX_IDS], tf.int32, name="input_ids")])
    def encode(input_ids):
        count = tf.reduce_sum(tf.cast(input_ids[0] >= 0, tf.int32))
        values = input_ids[0][:count]
        feeds = {
            "indices": tf.stack([tf.zeros([count], tf.int64), tf.range(count, dtype=tf.int64)], axis=1),
            "values": values,
            "shape": tf.stack([tf.constant(1, tf.int64), tf.cast(count, tf.int64)]),
            "embeddings": tf.gather(rows, values),
        }
        (vector,) = tf.compat.v1.import_graph_def(
            graph,
            input_map={name: feeds[name] for name in placeholders},
            return_elements=["Identity:0"],
            name="muse",
        )
        return tf.identity(vector, name="embedding")

    converter = tf.lite.TFLiteConverter.from_concrete_functions([encode.get_concrete_function()], encode)
    converter.target_spec.supported_ops = [tf.lite.OpsSet.TFLITE_BUILTINS]
    converter.optimizations = [tf.lite.Optimize.DEFAULT]
    model = flatbuffer_utils.convert_bytearray_to_object(bytearray(converter.convert()))
    main = model.subgraphs[0]
    for index in main.outputs:
        main.tensors[index].shape = np.array([1, DIMENSION], dtype=np.int32)
        main.tensors[index].shapeSignature = None
    return bytes(flatbuffer_utils.convert_object_to_bytearray(model))


def write_bundle(path, model, tokenizer):
    with zipfile.ZipFile(path, "w") as bundle:
        for name, content in ((BUNDLE_MODEL, model), (BUNDLE_TOKENIZER, tokenizer)):
            entry = zipfile.ZipInfo(name, date_time=BUNDLE_TIME)
            entry.compress_type = zipfile.ZIP_STORED
            entry.external_attr = 0o644 << 16
            # The default is the system the script runs on.
            entry.create_system = 3
            bundle.writestr(entry, content)


def cosines_to_published(published, model, tokenizer):
    """The converted model against the published one, for each of SAMPLES."""
    pieces = sentencepiece.SentencePieceProcessor(model_proto=tokenizer)
    expected = published.signatures["serving_default"](tf.constant(SAMPLES))["outputs"].numpy()
    interpreter = tf.lite.Interpreter(model_content=model)
    interpreter.allocate_tensors()
    source = interpreter.get_input_details()[0]["index"]
    target = interpreter.get_output_details()[0]["index"]
    cosines = []
    for text, reference in zip(SAMPLES, expected):
        ids = pieces.encode(text, add_bos=True, add_eos=True)
        if len(ids) > MAX_IDS:
            sys.exit("a sample is longer than the model's input: %d ids" % len(ids))
        interpreter.set_tensor(source, np.array([ids + [-1] * (MAX_IDS - len(ids))], dtype=np.int32))
        interpreter.invoke()
        vector = interpreter.get_tensor(target)[0]
        cosines.append(float(vector @ reference / np.linalg.norm(vector) / np.linalg.norm(reference)))
    return cosines


def main():
    parser = argparse.ArgumentParser(description="Build the bundled memory-search model.")
    parser.add_argument("--archive", required=True, help="the .tar.gz downloaded from Kaggle")
    parser.add_argument("--out", default=DEFAULT_OUT, help="where to write the model")
    arguments = parser.parse_args()

    actual = sha256(arguments.archive)
    if actual != UPSTREAM_SHA256:
        sys.exit("%s is not the published archive: SHA-256 %s" % (arguments.archive, actual))
    with tempfile.TemporaryDirectory() as directory:
        with tarfile.open(arguments.archive) as archive:
            archive.extractall(directory, filter="data")
        published, graph_def = freeze(directory)
        tokenizer = tokenizer_model(graph_def)
        model = convert(graph_def, embedding_table({node.name: node for node in graph_def.node}))
        cosines = cosines_to_published(published, model, tokenizer)
    for text, cosine in zip(SAMPLES, cosines):
        print("%.4f  %s" % (cosine, text[:60]))
    if min(cosines) < MIN_COSINE:
        sys.exit("the converted model disagrees with the published one: see the cosines above")
    write_bundle(arguments.out, model, tokenizer)

    written = sha256(arguments.out)
    print("wrote %s: %d bytes, SHA-256 %s" % (arguments.out, os.path.getsize(arguments.out), written))
    if written != MODEL_SHA256:
        print("this is NOT the file the app ships (%s)" % MODEL_SHA256)


if __name__ == "__main__":
    main()
