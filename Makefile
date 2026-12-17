.PHONY: test
test:
	env node test/generate.mjs java
	javac --release 17 -Xlint:all -d build src/greenpack/*.java test/*.java
	gzip -dc test/vectors.gz | java -cp build Test
