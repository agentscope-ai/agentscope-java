.PHONY: all build install clients console control-plane java test images up e2e
all: build
build: clients control-plane java

install:
	pnpm install --frozen-lockfile
	pnpm --dir ../personal-agent install --frozen-lockfile
	npm --prefix control-plane/console ci --no-audit --no-fund

clients:
	pnpm run build
	pnpm --dir ../personal-agent run build

console:
	npm --prefix control-plane/console run build

control-plane: console
	$(MAKE) -C control-plane build

java:
	tools/managed-native.sh java

test:
	pnpm test
	pnpm --dir ../personal-agent test
	npm --prefix control-plane/console test
	npm --prefix control-plane/console run lint
	$(MAKE) -C control-plane test
	mvn -B -ntp -T1C -f ../../pom.xml -Pmanaged-agents -pl :managed-agents-agent-service,:managed-agents-gateway,:managed-agents-tool-worker,:managed-agents-client -am verify
	mvn -B -ntp -T1C -f ../../pom.xml -Pmanaged-agents -pl :managed-agents-agent-service,:managed-agents-gateway,:managed-agents-tool-worker,:managed-agents-client -am spotless:check

images:
	tools/managed-native.sh build

up:
	tools/managed-native.sh up -d --wait

e2e:
	tools/managed-native.sh test-clients
