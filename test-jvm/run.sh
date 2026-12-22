#!/usr/bin/env bash
set -e
cd "$(dirname "$0")/.."
export JAVA_HOME=${JAVA_HOME:-$HOME/.toolchain/jdk-17}
export PATH="$JAVA_HOME/bin:$PATH"
S=app/src/main/java/com/elegantgeek/mihomemcp
rm -rf /tmp/mcp_test_classes && mkdir -p /tmp/mcp_test_classes
javac -encoding UTF-8 -d /tmp/mcp_test_classes \
  $S/core/mcp/MiniJson.java $S/core/mcp/McpBackend.java $S/core/mcp/McpControlResult.java \
  $S/core/mcp/McpDeviceView.java $S/core/mcp/McpException.java $S/core/mcp/McpHttpHandler.java \
  $S/core/mcp/McpJsonRpc.java $S/core/mcp/McpRegistry.java $S/core/mcp/McpResult.java \
  $S/core/mcp/McpSceneView.java $S/core/mcp/McpSensorView.java $S/core/mcp/McpStateView.java \
  $S/core/mcp/McpTool.java $S/core/mcp/ListDevicesTool.java $S/core/mcp/GetDeviceStateTool.java \
  $S/core/mcp/ControlDeviceTool.java $S/core/mcp/ListRoomsTool.java $S/core/mcp/ListScenesTool.java \
  $S/core/mcp/RunSceneTool.java $S/core/mcp/RefreshDevicesTool.java $S/core/mcp/ListSensorsTool.java \
  $S/core/mcp/GetDeviceCapabilitiesTool.java $S/core/mcp/SpeakerControlTool.java \
  $S/core/http/McpHttpServer.java test-jvm/McpHttpTest.java
java -cp /tmp/mcp_test_classes McpHttpTest
