package systemdesign.dataprocessing.lakehouse;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Evolução de schema com arquivos antigos que nunca são reescritos.
 *
 * O schema muda (renomear, adicionar, apagar e recriar, reordenar), mas os arquivos de ontem continuam como
 * foram gravados. Na leitura, cada coluna do schema atual precisa ser achada no arquivo antigo. Três jeitos:
 *  - POR POSIÇÃO (CSV, Hive com ORC por posição): a 3ª coluna do schema é a 3ª do arquivo;
 *  - POR NOME (Hive com Parquet por nome): procura uma coluna com o mesmo nome;
 *  - POR ID (Iceberg): cada coluna nasce com um id que nunca é reaproveitado, e o arquivo guarda os ids.
 */
final class SchemaEvolution {

    record Field(int id, String name) {
    }

    enum Resolve { POSITION, NAME, ID }

    /** Um arquivo gravado com um schema: os campos dele e os valores, coluna a coluna. */
    record OldFile(List<Field> fields, List<Object[]> rows) {
    }

    /** O que se espera ler, para conferir: o valor "verdadeiro" de cada campo do schema atual em cada linha. */
    interface Truth {
        Object expected(Field current, Object[] oldRow, List<Field> oldFields);
    }

    static Object read(Resolve how, Field f, int position, OldFile file, Object[] row) {
        List<Field> fs = file.fields();
        switch (how) {
            case POSITION:
                return position < fs.size() ? row[position] : null;
            case NAME:
                for (int i = 0; i < fs.size(); i++) if (fs.get(i).name().equals(f.name())) return row[i];
                return null;
            default:
                for (int i = 0; i < fs.size(); i++) if (fs.get(i).id() == f.id()) return row[i];
                return null;
        }
    }

    /** Fração de valores lidos errado (diferentes do esperado) sobre todos os valores do schema atual. */
    static double wrongFraction(Resolve how, List<Field> current, OldFile file, Truth truth) {
        long total = 0, wrong = 0;
        for (Object[] row : file.rows()) {
            for (int p = 0; p < current.size(); p++) {
                Field f = current.get(p);
                total++;
                if (!Objects.equals(read(how, f, p, file, row), truth.expected(f, row, file.fields()))) wrong++;
            }
        }
        return (double) wrong / total;
    }

    /** Valor verdadeiro: o da coluna de MESMO ID no arquivo antigo; coluna nova (id que o arquivo não tem) = null. */
    static Object byIdentity(Field f, Object[] row, List<Field> oldFields) {
        for (int i = 0; i < oldFields.size(); i++) if (oldFields.get(i).id() == f.id()) return row[i];
        return null;
    }

    static List<Object[]> sampleRows(int n) {
        List<Object[]> out = new ArrayList<>();
        String[] regions = {"SP", "RJ", "MG", "BA", "PR"};
        for (int i = 0; i < n; i++) out.add(new Object[]{(long) i, regions[i % regions.length], (long) (1_000 + i * 37 % 9_000)});
        return out;
    }
}
