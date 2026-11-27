#!/bin/bash
SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)

ARCH=$(uname -m)
if [ "$ARCH" = "x86_64" ] || [ "$ARCH" = "amd64" ]; then
    JAVA_HOME=$SCRIPT_DIR/jdk/linux-x64
elif [ "$ARCH" = "aarch64" ] || [ "$ARCH" = "arm64" ]; then
    JAVA_HOME=$SCRIPT_DIR/jdk/linux-arm64
else
    echo "Unsupported architecture: $ARCH"
    exit 1
fi

# 用内置 JRE 的绝对路径启动，不依赖 PATH 里的 java：主机上的 java 可能是 JDK 21+，跑不起来（VM 初始化失败）
JAVA_CMD=$JAVA_HOME/bin/java
if [ ! -f "$JAVA_HOME/lib/rt.jar" ]; then
    echo "内置 Java 运行时不完整（缺 $JAVA_HOME/lib/rt.jar）：包可能没解压全，请重新解压完整压缩包"
    exit 1
fi

mkdir -p $SCRIPT_DIR/logs
mkdir -p $SCRIPT_DIR/data/backup

echo "========================================"
echo "  宠物店管理系统 v${project.version} 启动中..."
echo "========================================"

nohup "$JAVA_CMD" -Dfile.encoding=UTF-8 -Duser.timezone=Asia/Shanghai \
  -jar $SCRIPT_DIR/pet-shop.jar \
  --spring.config.additional-location=file:$SCRIPT_DIR/config/application.yml \
  > /dev/null 2>&1 &

echo $! > $SCRIPT_DIR/app.pid
echo "已启动 PID=$(cat $SCRIPT_DIR/app.pid)"
echo "访问 http://localhost:8080   日志 logs/console.log"
echo "使用 stop.sh 停止应用"

exit 0
