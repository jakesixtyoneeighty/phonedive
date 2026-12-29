"""Export a single streaming graph by averaging the two trained logits."""

import onnx
from onnx import helper


def combine(first, second, dest):
    base = onnx.load(first)
    nodes, tensors, logits = [], [], []
    for path, prefix in ((first, "change/"), (second, "pool/")):
        branch = onnx.compose.add_prefix(onnx.load(path), prefix).graph
        sigmoid = branch.node[-1]
        assert sigmoid.op_type == "Sigmoid" and sigmoid.output[0] == branch.output[0].name
        logits.append(sigmoid.input[0])
        tensors.extend(branch.initializer)
        for node in branch.node[:-1]:
            for i, name in enumerate(node.input):
                if name == branch.input[0].name:
                    node.input[i] = "features"
            nodes.append(node)
    nodes.extend([helper.make_node("Mean", logits, ["mean"]),
                  helper.make_node("Sigmoid", ["mean"], ["probability"])])
    graph = helper.make_graph(nodes, "Hey Mojo", list(base.graph.input),
                              list(base.graph.output), tensors)
    model = helper.make_model(graph, ir_version=base.ir_version,
                              opset_imports=list(base.opset_import))
    onnx.checker.check_model(model, full_check=True)
    onnx.save(model, dest)
