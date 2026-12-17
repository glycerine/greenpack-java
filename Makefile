.PHONY: test
test:
	javac --release 17 -Xlint:all -d build src/greenpack/*.java test/*.java
	gzip -dc test/vectors.gz | java -cp build Test
