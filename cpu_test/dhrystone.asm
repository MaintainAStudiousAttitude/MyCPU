
dhrystone.elf:     file format elf64-littleriscv


Disassembly of section .text:

0000000080000000 <_start>:
    80000000:	00008137          	lui	sp,0x8
    80000004:	0011011b          	addiw	sp,sp,1 # 8001 <_start-0x7fff7fff>
    80000008:	01011113          	slli	sp,sp,0x10
    8000000c:	018000ef          	jal	80000024 <main>
    80000010:	00080337          	lui	t1,0x80
    80000014:	0013031b          	addiw	t1,t1,1 # 80001 <_start-0x7ff7ffff>
    80000018:	00c31313          	slli	t1,t1,0xc
    8000001c:	00a32023          	sw	a0,0(t1)
    80000020:	0000006f          	j	80000020 <_start+0x20>

0000000080000024 <main>:
    80000024:	01400713          	li	a4,20
    80000028:	00100793          	li	a5,1
    8000002c:	00000693          	li	a3,0
    80000030:	00078613          	mv	a2,a5
    80000034:	fff7071b          	addiw	a4,a4,-1
    80000038:	00f687bb          	addw	a5,a3,a5
    8000003c:	00060693          	mv	a3,a2
    80000040:	fe0718e3          	bnez	a4,80000030 <main+0xc>
    80000044:	00003737          	lui	a4,0x3
    80000048:	ac270713          	addi	a4,a4,-1342 # 2ac2 <_start-0x7fffd53e>
    8000004c:	40e787b3          	sub	a5,a5,a4
    80000050:	00f03533          	snez	a0,a5
    80000054:	00150513          	addi	a0,a0,1
    80000058:	00008067          	ret
