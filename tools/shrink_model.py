"""Reduce a la mitad el tamaño de un modelo ONNX guardando sus pesos grandes en fp16.

Cada peso float32 grande se guarda como float16 y se añade un nodo Cast a float32 con el
nombre original, así el resto del grafo no cambia y el cálculo sigue siendo float32.
ONNX Runtime pliega esos Cast al cargar el modelo (constant folding).

Uso: python shrink_model.py entrada.onnx salida.onnx
"""
import sys

import numpy as np
import onnx
from onnx import TensorProto, helper, numpy_helper

MIN_ELEMENTS = 1024   # solo pesos grandes
FP16_MAX = 60000.0    # no convertir si un valor se saldría del rango de fp16


def main(src: str, dst: str) -> None:
    model = onnx.load(src)
    graph = model.graph
    input_names = {i.name for i in graph.input}

    kept, casts, converted = [], [], 0
    for init in graph.initializer:
        if init.data_type != TensorProto.FLOAT or int(np.prod(init.dims)) < MIN_ELEMENTS:
            kept.append(init)
            continue
        arr = numpy_helper.to_array(init)
        if not np.isfinite(arr).all() or float(np.abs(arr).max()) > FP16_MAX:
            kept.append(init)
            continue
        half = numpy_helper.from_array(arr.astype(np.float16), init.name + "__fp16")
        kept.append(half)
        casts.append(
            helper.make_node("Cast", [half.name], [init.name], to=TensorProto.FLOAT,
                             name="cast_" + init.name)
        )
        converted += 1

    # Si algún peso figuraba también como entrada del grafo, quitarlo (ahora es salida de un Cast)
    for name in list(input_names):
        if any(c.output[0] == name for c in casts):
            graph.input.remove(next(i for i in graph.input if i.name == name))

    del graph.initializer[:]
    graph.initializer.extend(kept)
    nodes = casts + list(graph.node)
    del graph.node[:]
    graph.node.extend(nodes)

    onnx.save(model, dst)
    print(f"pesos convertidos a fp16: {converted}")


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
