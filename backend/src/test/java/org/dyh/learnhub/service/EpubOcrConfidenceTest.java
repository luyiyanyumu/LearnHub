package org.dyh.learnhub.service;

import org.dyh.learnhub.service.DocumentIngestionService.Block;
import org.dyh.learnhub.service.DocumentIngestionService.Extraction;
import org.dyh.learnhub.service.DocumentIngestionService.Page;
import org.dyh.learnhub.service.DocumentIngestionService.Presentation;
import org.dyh.learnhub.service.DocumentIngestionService.QualityReport;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class EpubOcrConfidenceTest {
    private static final String PROGRAM="int sample(int delta) {\n    return delta + 17;\n}";
    private static final String NOTICE="本次要求 EPUB 插图使用本地 OCR："+EpubImageOcr.PROFILE;
    private static final String OLD_WARNING="本地图片扫描仍有需核对或请求失败区域，已保留合格文字与原图";

    @Test void singleReadingRequiresHighConfidenceAndUnambiguousSyntax() {
        assertEquals(1,code(PROGRAM,.97).accepted());
        assertEquals(EpubOcrConfidence.LOW,code(PROGRAM,.78).reason());
        assertEquals(EpubOcrConfidence.SYMBOL,code("sum = index++*index++;",.99).reason());
        assertEquals(EpubOcrConfidence.SYMBOL,code("\\begin{aligned}\nint delta = 17;\n\\end{aligned}",.99).reason());
        assertEquals(EpubOcrConfidence.SYMBOL,code("  int value = array[0]；",.99).reason());
        assertEquals(1,code("printf(\"结果，示例：%d\", value); // 说明，文字",.99).accepted());
        assertEquals(1,code("write(\"" + "\\\\".repeat(8_000) + "\");",.99).accepted());
    }

    @Test void agreementCoversIdentifiersKeywordsLiteralsAndEveryLine() {
        String same="int sample(int delta){\nreturn delta+17;\n}";
        assertEquals(1,EpubCodeImage.assess(PROGRAM,code(PROGRAM,.86),code(same,.86),null).accepted());
        assertConflict("sum += left;", "sum += list;");
        assertConflict("return a[0];", "return b[0];");
        assertConflict("return a[0];", "return a[6];");
        assertConflict("sum += left;", "sum -= left;");
        assertConflict("write(\"A B\");", "write(\"AB\");");
        assertConflict("prepare();\nupdate();\nfinish();","prepare();\nfinish();");
        assertConflict("prepare();\nfinish();","prepare();\nupdate();\nfinish();");
        assertConflict("while (value) {\nload();\n}","if (value) {\nload();\n}");
        var body="def load():\n    read()\n    commit()";
        var alternate=body.replace("    commit()", "commit()");
        assertEquals(1,EpubCodeImage.assess(body,reading(body,.85,"python"),reading(alternate,.87,"python"),null).rejected());
    }

    @Test void upgradesOnlyEligibleLocalMarkersAndKeepsManualEditsAndPartialEvidence() {
        var originals=List.of(figure(1),figure(2),figure(3),figure(4),figure(5),figure(6),figure(7));
        var oldCode=marker(originals.get(0),"code",PROGRAM,.96,0,1);
        var doubtful=marker(originals.get(1),"code","return O;",.98,0,1);
        var plain=marker(originals.get(2),"para","Synthetic diagram transcript",.85,0,1);
        var mixed=marker(originals.get(3),"para","Readable part of a drawing",.96,3,1);
        var edit=DocumentBlockReview.confirm(marker(originals.get(4),"code",PROGRAM,.95,0,1),
                "code","int keep() {\n  return 13;\n}","c",originals.get(4).src());
        var choice=DocumentBlockReview.keepImage(marker(originals.get(5),"para","Ignored diagram",.97,0,1), originals.get(5).src());
        // A marker whose parent is missing cannot lend its text to the index.
        var orphan=marker(figure(8),"code","printf(\"orphan\");",.99,0,1);
        var empty=new Block(originals.get(6).id()+"-local-scan","para","","",1,null,0,0,null,"empty",false,-1,-1,
                0,originals.get(6).src(),null,null,"；结果：empty；合格块：0；待核对块：0；尝试次数：1",null,-1,-1,
                new Presentation(null,"annotation",null,null,null,"local-scan:"+EpubImageOcr.PROFILE+":"+originals.get(6).src()));
        var blocks=new ArrayList<>(originals);
        blocks.addAll(List.of(oldCode,doubtful,plain,mixed,edit,choice,empty,orphan));
        var input=extraction(blocks);
        var result=DocumentMediaProcessor.upgradeEpubImageReviews(input);
        var byId=result.pages().getFirst().blocks().stream().collect(Collectors.toMap(Block::id,b->b));
        assertSame(result,DocumentMediaProcessor.upgradeEpubImageReviews(result));
        assertFalse(oldCode.indexed());
        assertTrue(byId.get(oldCode.id()).indexed());
        assertTrue(result.text().contains("return delta + 17;"));
        assertTrue(result.markdown().contains("\n    return delta + 17;"));
        assertTrue(result.text().contains("Synthetic diagram transcript"));
        assertTrue(result.text().contains("Readable part of a drawing"));
        assertTrue(DocumentMediaProcessor.localScanNeedsReview(byId.get(mixed.id())));
        assertTrue(DocumentMediaProcessor.localScanNeedsReview(byId.get(doubtful.id())));
        assertFalse(byId.get(doubtful.id()).indexed());
        assertEquals(edit.latexMessage(),byId.get(edit.id()).latexMessage());
        assertEquals(edit.cleanText(),byId.get(edit.id()).cleanText());
        assertEquals(choice.quality(),byId.get(choice.id()).quality());
        assertEquals(empty.latexMessage(),byId.get(empty.id()).latexMessage());
        assertEquals(orphan.latexMessage(),byId.get(orphan.id()).latexMessage());
        assertFalse(result.text().contains("orphan"));
        var progress=DocumentMediaProcessor.localScanProgress(result);
        assertEquals(2, progress.needsReview());
        assertEquals(5, progress.completed());
    }

    @Test void historicalReviewWarningClearsOnlyAfterAllImagesHaveSettled() {
        var figure=figure(1);
        var pending=extraction(List.of(figure,marker(figure,"code",PROGRAM,.96,0,1)));
        assertTrue(DocumentCleaningStatus.currentReport(pending,figure.src()::equals).partial());
        var ready=DocumentMediaProcessor.upgradeEpubImageReviews(pending);
        assertFalse(DocumentCleaningStatus.currentReport(ready,figure.src()::equals).partial());
        assertTrue(DocumentCleaningStatus.currentReport(ready, ignored -> false).partial());
    }

    private static void assertConflict(String preferred, String other) {
        assertEquals(EpubOcrConfidence.CONFLICT,EpubCodeImage.assess(preferred,
                code(preferred,.97),code(other,.95),null).reason());
    }

    private static EpubImageOcr.Transcript reading(String text, double score, String lang) {
        return EpubImageOcr.classify(List.of(new EpubImageOcr.Piece(text,score,"code",lang)));
    }
    private static EpubImageOcr.Transcript code(String text, double score) { return reading(text,score,"c"); }

    private static Block figure(int number) {
        return new Block("p1-b"+number,"figure","","",1,null,0,0,null,"non_text",false,-1,-1,0,
                "assets/"+String.format("%064x",number)+".png",null,null,null);
    }
    private static Block marker(Block figure,String type,String text,double score,int accepted,int rejected) {
        boolean code="code".equals(type);
        return new Block(figure.id()+"-local-scan",type,text,text,1,null,0,0,score,
                accepted>0?"accepted":"local_scan_review",accepted>0,-1,-1,0,figure.src(),null,null,
                "本地图片扫描："+EpubImageOcr.PROFILE+"；结果：needs_review；合格块："+accepted+"；待核对块："+rejected+"；尝试次数：1",
                code?DocumentMarkdownWriter.fenced(text,"c"):null,-1,-1,
                new Presentation(null,code?"block":"annotation",null,null,null,"local-scan:"+EpubImageOcr.PROFILE+":"+figure.src()));
    }
    private static Extraction extraction(List<Block> blocks) {
        return new Extraction("ok","",0,null,"0".repeat(64),DocumentIngestionService.PIPELINE_VERSION,
                List.of(new Page(1,200,300,"chapter","text",blocks)),
                new QualityReport(1,1,0,0,null,List.of(NOTICE,OLD_WARNING),false,true));
    }
}
