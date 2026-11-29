ENTRY( _start )

MEMORY
{
	/* B8-OTA: 0x0000~0x3FFF 是常驻 bootloader (Ld/BootLink.ld), 应用从 0x4000 起。
	 * LENGTH = 432K = 0x6C000, 与 config.h 的 APP_FLASH_MAX_SIZE 一致。
	 * ⚠ 不要改回 448K/0x0: 那会让应用链接进 bootloader 区, 首烧/OTA 都会覆盖
	 *   bootloader, 掉电即砖。config.h 与 tools/mk_image.py 都按 0x4000 校验。 */
	FLASH (rx) : ORIGIN = 0x00004000, LENGTH = 432K
	RAM (xrw) : ORIGIN = 0x20000000, LENGTH = 256K
}

SECTIONS
{
	.init :
	{
		_sinit = .;
		. = ALIGN(4);
		KEEP(*(SORT_NONE(.init)))
		/*------------------------------------------------------------------------
		 * 应用镜像描述符 (app descriptor) —— 固定在应用区 +0x100 = 0x4100。
		 *
		 * 为什么放在 .init 里而不是独立段: 这里 LMA/VMA 都是 0x4100, 且
		 *   .init 的填充字节会随镜像一起落在 flash 上, bootloader 只需一个
		 *   常量地址 0x4100 就能读到它 (见 User/ota_meta.h)。
		 * 为什么需要 0x100 的填充: 描述符必须在固定地址; .init 代码本身只有
		 *   4B (`j handle_reset`), 用 ALIGN(0x100) 把描述符推到 0x4100。
		 * ⚠ 0x4000~0x40FF 是 .init 的填充 (0x00), 不要往里放代码; 描述符字段
		 *   由 tools/mk_image.py 在构建后打补丁 (镜像尺寸/CRC), 源码里是 0。
		 *------------------------------------------------------------------------*/
		. = ALIGN(0x100);
		PROVIDE(_app_desc = .);
		KEEP(*(SORT_NONE(.app_desc)))
		. = ALIGN(4);
		_einit = .;
	} >FLASH AT>FLASH
	
 /*   .vector :
    {
        *(.vector);
    } >FLASH AT>FLASH */
        
    .highcode_initlalign :  
    {       
        . = ALIGN(4);
        PROVIDE(_highcode_init_lma = .); 
    } >FLASH AT>FLASH 
    
    .highcode_init : 
    {
        PROVIDE(_highcode_init_vma_start = .);
        . = ALIGN(1024);
        *(.vector);
		KEEP(*(SORT_NONE(.vector_handler)))
        *(.highcode_init);
        *(.highcode_init.*);
		. = ALIGN(4); 
        PROVIDE(_highcode_init_vma_end = .);
    } >RAM AT>FLASH
    
    .highcodelalign :  
    {       
        . = ALIGN(4);
        PROVIDE(_highcode_lma = .); 
    } >FLASH AT>FLASH 
    
    .highcode : 
    {
        . = ALIGN(4);
        PROVIDE(_highcode_vma_start = .);
        *(.highcode);
        *(.highcode.*);
        *(.highcode_lp);
        *(.highcode_lp.*);
        *(.highcode_sci);
        *(.highcode_sci.*);  
		. = ALIGN(4); 
        PROVIDE(_highcode_vma_end = .);
    } >RAM AT>FLASH
     
	.text :
	{
		. = ALIGN(4);
		KEEP(*(SORT_NONE(.handle_reset)))
		*(.text)
		*(.text.*)
		*(.rodata)
		*(.rodata*)
  *(.sdata2.*)
		*(.glue_7)
		*(.glue_7t)
		*(.gnu.linkonce.t.*)
		. = ALIGN(4);
	} >FLASH AT>FLASH 

	.fini :
	{
		KEEP(*(SORT_NONE(.fini)))
		. = ALIGN(4);
	} >FLASH AT>FLASH

	PROVIDE( _etext = . );
	PROVIDE( _eitcm = . );	

	.preinit_array  :
	{
	  PROVIDE_HIDDEN (__preinit_array_start = .);
	  KEEP (*(.preinit_array))
	  PROVIDE_HIDDEN (__preinit_array_end = .);
	} >FLASH AT>FLASH 
	
	.init_array     :
	{
	  PROVIDE_HIDDEN (__init_array_start = .);
	  KEEP (*(SORT_BY_INIT_PRIORITY(.init_array.*) SORT_BY_INIT_PRIORITY(.ctors.*)))
	  KEEP (*(.init_array EXCLUDE_FILE (*crtbegin.o *crtbegin?.o *crtend.o *crtend?.o ) .ctors))
	  PROVIDE_HIDDEN (__init_array_end = .);
	} >FLASH AT>FLASH 
	
	.fini_array     :
	{
	  PROVIDE_HIDDEN (__fini_array_start = .);
	  KEEP (*(SORT_BY_INIT_PRIORITY(.fini_array.*) SORT_BY_INIT_PRIORITY(.dtors.*)))
	  KEEP (*(.fini_array EXCLUDE_FILE (*crtbegin.o *crtbegin?.o *crtend.o *crtend?.o ) .dtors))
	  PROVIDE_HIDDEN (__fini_array_end = .);
	} >FLASH AT>FLASH 
	
	.ctors          :
	{
	  /* gcc uses crtbegin.o to find the start of
	     the constructors, so we make sure it is
	     first.  Because this is a wildcard, it
	     doesn't matter if the user does not
	     actually link against crtbegin.o; the
	     linker won't look for a file to match a
	     wildcard.  The wildcard also means that it
	     doesn't matter which directory crtbegin.o
	     is in.  */
	  KEEP (*crtbegin.o(.ctors))
	  KEEP (*crtbegin?.o(.ctors))
	  /* We don't want to include the .ctor section from
	     the crtend.o file until after the sorted ctors.
	     The .ctor section from the crtend file contains the
	     end of ctors marker and it must be last */
	  KEEP (*(EXCLUDE_FILE (*crtend.o *crtend?.o ) .ctors))
	  KEEP (*(SORT(.ctors.*)))
	  KEEP (*(.ctors))
	} >FLASH AT>FLASH 
	
	.dtors          :
	{
	  KEEP (*crtbegin.o(.dtors))
	  KEEP (*crtbegin?.o(.dtors))
	  KEEP (*(EXCLUDE_FILE (*crtend.o *crtend?.o ) .dtors))
	  KEEP (*(SORT(.dtors.*)))
	  KEEP (*(.dtors))
	} >FLASH AT>FLASH 

	.dlalign :
	{
		. = ALIGN(4); 
		PROVIDE(_data_lma = .);
	} >FLASH AT>FLASH

	.data :
	{
		. = ALIGN(4); 
		PROVIDE(_data_vma = .);
    	*(.gnu.linkonce.r.*)
    	*(.data .data.*)
    	*(.gnu.linkonce.d.*)
		. = ALIGN(8);
    	PROVIDE( __global_pointer$ = . + 0x800 );
    	*(.sdata .sdata.*)
    	*(.gnu.linkonce.s.*)
    	. = ALIGN(8);
    	*(.srodata.cst16)
    	*(.srodata.cst8)
    	*(.srodata.cst4)
    	*(.srodata.cst2)
    	*(.srodata .srodata.*)
    	. = ALIGN(4);
		PROVIDE( _edata = .);
	} >RAM AT>FLASH

	/* 应用镜像在 CodeFlash 上的连续跨度: [0x4000, _app_image_end)。
	 * 末尾的 .data 是最后一个有 LMA 内容的段, 因此这个符号就是 Intel HEX 的
	 * 最高地址 (按 4 字节向上对齐)。构建后工具用它校验 size, bootloader 用
	 * app descriptor 里的值做同类判断, 不依赖本符号。 */
	PROVIDE( _app_image_start = ORIGIN(FLASH) );
	PROVIDE( _app_image_end = ALIGN(LOADADDR(.data) + SIZEOF(.data), 4) );

	.bss :
	{
		. = ALIGN(4);
		PROVIDE( _sbss = .);
  	    *(.sbss*)
        *(.gnu.linkonce.sb.*)
		*(.bss*)
     	*(.gnu.linkonce.b.*)		
		*(COMMON*)
		. = ALIGN(4);
		PROVIDE( _ebss = .);
	} >RAM AT>FLASH

	PROVIDE( _end = _ebss);
	PROVIDE( end = . );
	
	.stack ORIGIN(RAM)+LENGTH(RAM) :
	{
		. = ALIGN(4);
		PROVIDE(_eusrstack = . );
	} >RAM  

	/* 跨构建契约: 描述符固定在 +0x100; 镜像不得越过应用区上限。
	 * 这两条一旦失败, 说明有人改了 Link.ld/ota_meta.h 的地址口径, 必须
	 * 同步改 bootloader 与 tools/mk_image.py, 不允许带着错位出 hex。 */
	ASSERT(_app_desc == ORIGIN(FLASH) + 0x100,
	       "app descriptor must be at APP_FLASH_BASE + 0x100 (0x4100)")
	ASSERT((_app_image_end - ORIGIN(FLASH)) <= LENGTH(FLASH),
	       "app image exceeds 432KB application region")
}



